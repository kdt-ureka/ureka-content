-- V24: rag.search_contents_v1이 유형 조건을 쓰는 매핑 버전(genre-map-v2)을 거절한다
--      (ureka-docs 이슈 #126·#127, PR #129)
--
-- V22가 genre-map-v2를 지원 버전으로 등록했다. 이 매핑 버전의 그룹 규칙에는 유형 조건(content_types)이
-- 있는데, v1 함수는 유형 조건을 모른다. V20의 v1 함수는 mapping_version = 'genre-map-v2'인 요청을
-- 아래처럼 처리했다.
--   - 그룹에 content_types 키가 없는 요청: 매핑 규칙의 media_types와 must_genre_ids만 대조해서 통과시키고,
--     유형을 거르지 않은 결과를 OK로 돌려준다.
--   - 그룹에 content_types 키가 있는 요청: 모르는 키라서 INVALID_SEARCH_INPUT으로 거절한다.
-- 계약은 두 경우 모두 MAPPING_VERSION_MISMATCH로 거절하도록 정했다
-- (04_매핑버전_V16_계약.md "v1과 v2가 함께 있을 때").
--
-- 함수 본문은 V20과 같고, 바뀐 곳은 mapping_version 확인 바로 뒤의 IF 한 곳뿐이다(주석 "V24:"로 표시).
-- genre-map-v1 요청의 입력, 반환, 점수는 달라지지 않는다.
-- CREATE OR REPLACE는 함수 소유자와 EXECUTE 권한을 그대로 둔다. 새로 읽는 표는 없다
-- (catalog.mapping_group_rules의 SELECT는 V17이 주었다). 소유자 역할의 멤버십은 V20과 같은 방식으로
-- 이 파일 안에서만 잠깐 받고 바로 회수한다.
DO $$
BEGIN
    EXECUTE format('GRANT %I TO %I WITH INHERIT TRUE, SET TRUE',
        current_database() || '_rag_search_definer', current_user);
END $$;

CREATE OR REPLACE FUNCTION rag.search_contents_v1(
    p_query_embedding catalog.vector(1024),
    p_spec jsonb
) RETURNS jsonb
    LANGUAGE plpgsql SECURITY DEFINER SET search_path = pg_catalog, pg_temp AS $$
DECLARE
    v_mapping_version  TEXT := p_spec->>'mapping_version';
    v_policy_version   TEXT := p_spec->>'policy_version';
    v_profile          JSONB := p_spec->'embedding_profile';
    v_candidate_limit  INTEGER;
    v_region           TEXT := p_spec->>'region';
    v_offer_type       TEXT := p_spec->>'offer_type';
    -- filter_groups/ott_provider_ids/excluded_content_ids는 계약상 필수라 coalesce로 누락을
    -- 빈 배열로 바꾸지 않는다 — 키가 없으면 SQL NULL이 되고, jsonb_typeof(NULL) IS DISTINCT FROM
    -- 'array'가 NULL-안전하게 TRUE가 되어 아래 배열 타입 검사가 그대로 거절한다. release_date_ranges는
    -- 계약상 선택이라(생략/빈 배열 모두 허용) coalesce를 그대로 둔다.
    v_groups           JSONB := p_spec->'filter_groups';
    v_eras             JSONB := coalesce(p_spec->'release_date_ranges', '[]'::jsonb);
    v_ott_raw          JSONB := p_spec->'ott_provider_ids';
    v_excluded_raw     JSONB := p_spec->'excluded_content_ids';
    v_ott_ids          UUID[];
    v_excluded_ids     UUID[];
    v_norm             DOUBLE PRECISION;
    v_policy           RECORD;
    v_unknown_genre    TEXT;
    v_active_ott_count BIGINT;
    v_result           JSONB;
    v_grp              JSONB;
    v_era              JSONB;
    v_from_date        DATE;
    v_to_date          DATE;
    v_selected_ids     UUID[];
    v_given_genres     INTEGER[];
    v_actual_genres    INTEGER[];
    v_group_rule       RECORD;
    v_rule_count       INTEGER;
BEGIN
    -- -1) p_spec 전체 크기 상한(64KB). 다른 어떤 파싱보다 먼저 거절해 비용 남용을 막는다.
    IF octet_length(p_spec::TEXT) > 65536 THEN
        RAISE EXCEPTION 'p_spec이 64KB를 넘습니다'
            USING ERRCODE = '22023', DETAIL = '{"domain_code":"INVALID_SEARCH_INPUT"}';
    END IF;

    -- -0.5) p_spec이 JSON object인지, 스키마에 없는 키가 있는지(additionalProperties: false)
    -- 가장 먼저 본다. DECLARE의 p_spec->'key' 초기화들은 p_spec이 object가 아니어도 전부 SQL
    -- NULL이 되어 오류를 내지 않으므로, 이 검사를 여기서 먼저 해도 안전하다.
    IF jsonb_typeof(p_spec) IS DISTINCT FROM 'object' THEN
        RAISE EXCEPTION 'p_spec이 JSON object가 아닙니다'
            USING ERRCODE = '22023', DETAIL = '{"domain_code":"INVALID_SEARCH_INPUT"}';
    END IF;
    IF EXISTS (
        SELECT 1 FROM jsonb_object_keys(p_spec) k
        WHERE k NOT IN (
            'contract_version', 'mapping_version', 'policy_version', 'embedding_profile',
            'filter_groups', 'ott_provider_ids', 'excluded_content_ids', 'region', 'offer_type',
            'candidate_limit', 'release_date_ranges'
        )
    ) THEN
        RAISE EXCEPTION 'p_spec에 허용되지 않은 키가 있습니다'
            USING ERRCODE = '22023', DETAIL = '{"domain_code":"INVALID_SEARCH_INPUT"}';
    END IF;

    -- 0) 질의 벡터. catalog.vector(1024) 선언의 길이수식자는 PostgreSQL이 함수 호출에서
    --    강제하지 않으므로 차원을 직접 센다. NaN/Inf는 pgvector 입력 단계에서 이미 거절된다.
    IF catalog.vector_dims(p_query_embedding) IS DISTINCT FROM 1024 THEN
        RAISE EXCEPTION '질의 벡터 차원이 1024가 아닙니다'
            USING ERRCODE = '22023', DETAIL = '{"domain_code":"INVALID_SEARCH_INPUT"}';
    END IF;

    -- x가 real(float4)이라 x * x는 1e30처럼 큰 유한값에서 제곱이 float4 상한을 넘어 22003
    -- (value out of range: overflow)으로 새어 나갈 수 있다. double precision으로 올려 곱한
    -- 뒤 sum/sqrt하면 그 범위에서는 오버플로하지 않는다(그래도 norm은 1에서 한참 벗어나
    -- 아래 범위 검사가 정상적으로 거절한다).
    SELECT sqrt(sum((x::double precision) * (x::double precision))) INTO v_norm FROM unnest(p_query_embedding::real[]) AS x;
    IF v_norm IS NULL OR abs(v_norm - 1) > 0.01 THEN
        RAISE EXCEPTION '질의 벡터의 L2 norm이 1에 가깝지 않습니다'
            USING ERRCODE = '22023', DETAIL = '{"domain_code":"INVALID_SEARCH_INPUT"}';
    END IF;

    -- 1) p_spec 형식 검증. 숫자/UUID/날짜 캐스트보다 먼저 JSON 타입·형식·배열 길이를 확인해
    --    계약 밖 SQLSTATE 대신 22023+DETAIL로 거절한다.
    IF p_spec->>'contract_version' IS DISTINCT FROM 'rag-search-v1' THEN
        RAISE EXCEPTION 'contract_version을 지원하지 않습니다'
            USING ERRCODE = '22023', DETAIL = '{"domain_code":"INVALID_SEARCH_INPUT"}';
    END IF;

    -- region/offer_type: 계약 schema의 const "KR"/"flatrate"만 허용한다(필수). ->>'key'는 키
    -- 누락·JSON null 모두 SQL NULL로 바꾸는데 IS DISTINCT FROM이 NULL-안전해 누락·null·다른 값을
    -- 한 번에 거절한다. 지금까지는 검사 없이 바로 OTT 조건에 써서 틀려도 조용히 0건이 됐다.
    IF p_spec->>'region' IS DISTINCT FROM 'KR' THEN
        RAISE EXCEPTION 'region을 지원하지 않습니다'
            USING ERRCODE = '22023', DETAIL = '{"domain_code":"INVALID_SEARCH_INPUT"}';
    END IF;
    IF p_spec->>'offer_type' IS DISTINCT FROM 'flatrate' THEN
        RAISE EXCEPTION 'offer_type을 지원하지 않습니다'
            USING ERRCODE = '22023', DETAIL = '{"domain_code":"INVALID_SEARCH_INPUT"}';
    END IF;

    -- 자릿수를 1~3으로 미리 제한한다. 그러지 않으면 2147483648처럼 숫자 형식은 맞지만 ::INTEGER
    -- 캐스트가 22003(numeric_value_out_of_range)으로 오버플로해 우리 DETAIL이 붙지 않는다.
    -- 1~100 범위를 넘는 값은 바로 다음 범위 검사가 잡는다.
    IF jsonb_typeof(p_spec->'candidate_limit') IS DISTINCT FROM 'number' OR (p_spec->>'candidate_limit') !~ '^[0-9]{1,3}$' THEN
        RAISE EXCEPTION 'candidate_limit이 정수가 아니거나 자릿수가 너무 많습니다'
            USING ERRCODE = '22023', DETAIL = '{"domain_code":"INVALID_SEARCH_INPUT"}';
    END IF;
    v_candidate_limit := (p_spec->>'candidate_limit')::INTEGER;
    IF v_candidate_limit < 1 OR v_candidate_limit > 100 THEN
        RAISE EXCEPTION 'candidate_limit이 허용 범위(1~100)를 벗어났습니다'
            USING ERRCODE = '22023', DETAIL = '{"domain_code":"INVALID_SEARCH_INPUT"}';
    END IF;

    -- mapping_version이 문자열인지 먼저 본다. 숫자/object 등은 ->>로 텍스트가 나와 비어있지 않을
    -- 수 있어, 형식 검사 없이는 아래 MAPPING_VERSION_MISMATCH로 잘못 분류된다.
    IF jsonb_typeof(p_spec->'mapping_version') IS DISTINCT FROM 'string' OR v_mapping_version IS NULL OR btrim(v_mapping_version) = '' THEN
        RAISE EXCEPTION 'mapping_version이 없거나 문자열이 아닙니다'
            USING ERRCODE = '22023', DETAIL = '{"domain_code":"INVALID_SEARCH_INPUT"}';
    END IF;

    -- mapping_version을 기준 표의 활성 행과 대조한다(02 정의서 3장 41행: 실제 적용된 seed/정의
    -- 버전과 일치). 전환 중에는 옛/새 버전이 동시에 활성일 수 있다.
    IF NOT EXISTS (SELECT 1 FROM catalog.mapping_versions WHERE mapping_version = v_mapping_version AND is_active) THEN
        RAISE EXCEPTION 'mapping_version이 없거나 비활성입니다'
            USING ERRCODE = '22023', DETAIL = '{"domain_code":"MAPPING_VERSION_MISMATCH"}';
    END IF;
    -- V24: 유형 조건(content_types)이 있는 매핑 버전은 이 함수가 처리할 수 없다. 이 함수는 유형 조건을
    -- 모르기 때문에, 받으면 유형을 거르지 않은 결과를 오류 없이 돌려주게 된다. 그런 매핑 버전은
    -- rag.search_contents_v2만 받는다(04_매핑버전_V16_계약.md "v1과 v2가 함께 있을 때").
    IF EXISTS (
        SELECT 1 FROM catalog.mapping_group_rules
        WHERE mapping_version = v_mapping_version AND content_types IS NOT NULL
    ) THEN
        RAISE EXCEPTION 'mapping_version은 유형 조건을 쓰는 버전이라 search_contents_v2에서만 쓸 수 있습니다'
            USING ERRCODE = '22023', DETAIL = '{"domain_code":"MAPPING_VERSION_MISMATCH"}';
    END IF;

    -- policy_version도 같은 이유로 문자열인지 먼저 본다(아래 POLICY_VERSION_UNAVAILABLE로
    -- 잘못 분류되지 않게).
    IF jsonb_typeof(p_spec->'policy_version') IS DISTINCT FROM 'string' OR v_policy_version IS NULL OR btrim(v_policy_version) = '' THEN
        RAISE EXCEPTION 'policy_version이 없거나 문자열이 아닙니다'
            USING ERRCODE = '22023', DETAIL = '{"domain_code":"INVALID_SEARCH_INPUT"}';
    END IF;

    -- embedding_profile이 JSON object인지 먼저 본다(mapping_version/policy_version과 같은
    -- "형식 먼저, 값 대조는 그 다음" 패턴). 누락·null·배열 등 object가 아니면 값 비교 단계
    -- (EMBEDDING_PROFILE_MISMATCH)로 넘기지 않고 형식 오류로 거절한다.
    IF jsonb_typeof(v_profile) IS DISTINCT FROM 'object' THEN
        RAISE EXCEPTION 'embedding_profile이 JSON object가 아닙니다'
            USING ERRCODE = '22023', DETAIL = '{"domain_code":"INVALID_SEARCH_INPUT"}';
    END IF;

    -- additionalProperties: false. v_profile은 위에서 이미 object로 확인됐다.
    IF EXISTS (
        SELECT 1 FROM jsonb_object_keys(v_profile) k
        WHERE k NOT IN ('model', 'dimension', 'document_format', 'query_task', 'document_task')
    ) THEN
        RAISE EXCEPTION 'embedding_profile에 허용되지 않은 키가 있습니다'
            USING ERRCODE = '22023', DETAIL = '{"domain_code":"INVALID_SEARCH_INPUT"}';
    END IF;

    -- embedding_profile: 지금 계약이 지원하는 값은 이 한 조합뿐이다(02 정의서 3장). object
    -- 형식은 이미 확인됐으니 여기서부터는 키는 있는데 값이 다른 경우만 걸린다.
    IF v_profile->>'model' IS DISTINCT FROM 'gemini-embedding-001'
        OR jsonb_typeof(v_profile->'dimension') IS DISTINCT FROM 'number'
        OR (v_profile->'dimension')::TEXT IS DISTINCT FROM '1024'
        OR v_profile->>'document_format' IS DISTINCT FROM 'title_text'
        OR v_profile->>'query_task' IS DISTINCT FROM 'RETRIEVAL_QUERY'
        OR v_profile->>'document_task' IS DISTINCT FROM 'RETRIEVAL_DOCUMENT'
    THEN
        RAISE EXCEPTION '지원하지 않는 embedding_profile입니다'
            USING ERRCODE = '22023', DETAIL = '{"domain_code":"EMBEDDING_PROFILE_MISMATCH"}';
    END IF;

    -- filter_groups/release_date_ranges/ott_provider_ids/excluded_content_ids는 반드시 JSON
    -- 배열이어야 한다. jsonb_array_length는 배열이 아닌 값에 "cannot get array length of a
    -- scalar/non-array" 같은 원천 오류를 내는데, 그 SQLSTATE가 우연히 22023이어도 우리 DETAIL이
    -- 없어 도메인 코드로 분류되지 않는다 — 그래서 jsonb_array_length보다 먼저 타입을 본다.
    IF jsonb_typeof(v_groups) IS DISTINCT FROM 'array'
        OR jsonb_typeof(v_eras) IS DISTINCT FROM 'array'
        OR jsonb_typeof(v_ott_raw) IS DISTINCT FROM 'array'
        OR jsonb_typeof(v_excluded_raw) IS DISTINCT FROM 'array'
    THEN
        RAISE EXCEPTION 'filter_groups/release_date_ranges/ott_provider_ids/excluded_content_ids는 배열이어야 합니다'
            USING ERRCODE = '22023', DETAIL = '{"domain_code":"INVALID_SEARCH_INPUT"}';
    END IF;

    -- 배열 길이 상한(1차 값, CN/AI 합의 전까지의 비용 남용 방지).
    IF jsonb_array_length(v_groups) > 20
        OR jsonb_array_length(v_eras) > 20
        OR jsonb_array_length(v_ott_raw) > 50
        OR jsonb_array_length(v_excluded_raw) > 500
    THEN
        RAISE EXCEPTION '배열 길이가 상한을 벗어났습니다' USING ERRCODE = '22023', DETAIL = '{"domain_code":"INVALID_SEARCH_INPUT"}';
    END IF;

    -- filter_groups 원소 형식. any_genre_ids가 비어 있으면 거절한다(02 정의서 3장).
    FOR v_grp IN SELECT * FROM jsonb_array_elements(v_groups) LOOP
        IF jsonb_typeof(v_grp) IS DISTINCT FROM 'object' THEN
            RAISE EXCEPTION 'filter_groups 원소가 object가 아닙니다'
                USING ERRCODE = '22023', DETAIL = '{"domain_code":"INVALID_SEARCH_INPUT"}';
        END IF;
        -- additionalProperties: false. v_grp는 위에서 이미 object로 확인됐다.
        IF EXISTS (
            SELECT 1 FROM jsonb_object_keys(v_grp) k
            WHERE k NOT IN ('group_option_id', 'selected_option_ids', 'media_types', 'must_genre_ids', 'any_genre_ids')
        ) THEN
            RAISE EXCEPTION 'filter_groups 원소에 허용되지 않은 키가 있습니다'
                USING ERRCODE = '22023', DETAIL = '{"domain_code":"INVALID_SEARCH_INPUT"}';
        END IF;
        -- group_option_id/selected_option_ids/media_types 형식. ->>/jsonb_array_elements_text는
        -- 키가 없거나 JSON null인 원소를 SQL NULL로 바꾼다 — bare !~*/NOT IN은 NULL과 비교하면
        -- NULL이 되어 "거절"이 아니라 조용히 통과한다. 그래서
        -- jsonb_typeof(... ) IS DISTINCT FROM(NULL-safe)으로 먼저 걸러 OR로 묶거나, 원소 비교를
        -- jsonb_array_elements(_text 아님)로 바꿔 jsonb 자체를 비교한다(JSON null은 SQL NULL이
        -- 아닌 jsonb 'null' 값이라 NOT IN이 정상적으로 TRUE를 낸다).
        IF v_grp->>'group_option_id' IS NULL
            OR (v_grp->>'group_option_id') !~* '^[0-9a-f]{8}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{12}$'
        THEN
            RAISE EXCEPTION 'group_option_id가 없거나 UUID 형식이 아닙니다'
                USING ERRCODE = '22023', DETAIL = '{"domain_code":"INVALID_SEARCH_INPUT"}';
        END IF;
        -- selected_option_ids: 빈 배열은 스키마상 "형식"은 맞지만 선택지가 하나도 없다는 뜻이라
        -- UNKNOWN_OR_INACTIVE_OPTION(선택지 대조 단계)이 아니라 여기서 형식 오류로 먼저 거절한다.
        -- 중복 원소도 스키마의 uniqueItems를 어긴다 — UUID는 lower()로 정규화한 뒤 비교해
        -- 대소문자만 다른 같은 UUID도 중복으로 처리한다.
        IF jsonb_typeof(v_grp->'selected_option_ids') IS DISTINCT FROM 'array'
            OR jsonb_array_length(v_grp->'selected_option_ids') = 0
            OR EXISTS (
                SELECT 1 FROM jsonb_array_elements(v_grp->'selected_option_ids') sel
                WHERE jsonb_typeof(sel) IS DISTINCT FROM 'string'
                   OR (sel #>> '{}') !~* '^[0-9a-f]{8}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{12}$'
            )
            OR (SELECT count(*) FROM jsonb_array_elements_text(v_grp->'selected_option_ids')) IS DISTINCT FROM
               (SELECT count(DISTINCT lower(x)) FROM jsonb_array_elements_text(v_grp->'selected_option_ids') x)
        THEN
            RAISE EXCEPTION 'selected_option_ids가 비어 있거나 UUID 배열이 아니거나 중복 원소가 있습니다'
                USING ERRCODE = '22023', DETAIL = '{"domain_code":"INVALID_SEARCH_INPUT"}';
        END IF;
        -- media_types도 uniqueItems다.
        IF jsonb_typeof(v_grp->'media_types') IS DISTINCT FROM 'array'
            OR jsonb_array_length(v_grp->'media_types') NOT BETWEEN 1 AND 2
            OR EXISTS (SELECT 1 FROM jsonb_array_elements(v_grp->'media_types') mt WHERE mt NOT IN ('"movie"'::jsonb, '"tv"'::jsonb))
            OR (SELECT count(*) FROM jsonb_array_elements_text(v_grp->'media_types')) IS DISTINCT FROM
               (SELECT count(DISTINCT x) FROM jsonb_array_elements_text(v_grp->'media_types') x)
            OR jsonb_typeof(v_grp->'any_genre_ids') IS DISTINCT FROM 'array'
            OR jsonb_array_length(v_grp->'any_genre_ids') = 0
            OR jsonb_array_length(v_grp->'any_genre_ids') > 50
            OR (SELECT count(*) FROM jsonb_array_elements_text(v_grp->'any_genre_ids')) IS DISTINCT FROM
               (SELECT count(DISTINCT x) FROM jsonb_array_elements_text(v_grp->'any_genre_ids') x)
            OR jsonb_typeof(v_grp->'must_genre_ids') IS DISTINCT FROM 'array'
            OR jsonb_array_length(v_grp->'must_genre_ids') > 50
            OR (SELECT count(*) FROM jsonb_array_elements_text(v_grp->'must_genre_ids')) IS DISTINCT FROM
               (SELECT count(DISTINCT x) FROM jsonb_array_elements_text(v_grp->'must_genre_ids') x)
        THEN
            RAISE EXCEPTION 'filter_groups 원소 형식이 계약과 다릅니다'
                USING ERRCODE = '22023', DETAIL = '{"domain_code":"INVALID_SEARCH_INPUT"}';
        END IF;
        -- 자릿수를 1~9로 제한한다. 9자리까지는 int4 상한(2147483647)보다 항상 작아 뒤의
        -- genre_id::INTEGER 캐스트가 22003(numeric_value_out_of_range)으로 오버플로하지 않는다.
        -- 맨 앞자리는 1~9만 허용해(^[1-9]) 스키마의 minimum: 1을 지킨다 — 0은 형식 오류다.
        IF EXISTS (
            SELECT 1 FROM jsonb_array_elements((v_grp->'must_genre_ids') || (v_grp->'any_genre_ids')) g
            WHERE jsonb_typeof(g) IS DISTINCT FROM 'number' OR (g::TEXT) !~ '^[1-9][0-9]{0,8}$'
        ) THEN
            RAISE EXCEPTION 'genre_id가 정수가 아니거나 자릿수가 너무 많습니다'
                USING ERRCODE = '22023', DETAIL = '{"domain_code":"INVALID_SEARCH_INPUT"}';
        END IF;
    END LOOP;

    -- release_date_ranges 날짜 형식(연-월-일)과 실제 존재 여부. 형식이 맞아도 2월30일처럼 없는
    -- 날짜는 ::DATE 캐스트가 22008(datetime_field_overflow)로 실패하므로 감싸서 22023+DETAIL로
    -- 통일한다.
    FOR v_era IN SELECT * FROM jsonb_array_elements(v_eras) LOOP
        IF jsonb_typeof(v_era) IS DISTINCT FROM 'object' THEN
            RAISE EXCEPTION 'release_date_ranges 원소가 object가 아닙니다'
                USING ERRCODE = '22023', DETAIL = '{"domain_code":"INVALID_SEARCH_INPUT"}';
        END IF;
        -- additionalProperties: false. v_era는 위에서 이미 object로 확인됐다.
        IF EXISTS (
            SELECT 1 FROM jsonb_object_keys(v_era) k WHERE k NOT IN ('from', 'to')
        ) THEN
            RAISE EXCEPTION 'release_date_ranges 원소에 허용되지 않은 키가 있습니다'
                USING ERRCODE = '22023', DETAIL = '{"domain_code":"INVALID_SEARCH_INPUT"}';
        END IF;
        IF jsonb_typeof(v_era->'from') IS DISTINCT FROM 'string' OR jsonb_typeof(v_era->'to') IS DISTINCT FROM 'string'
            OR (v_era->>'from') !~ '^\d{4}-\d{2}-\d{2}$' OR (v_era->>'to') !~ '^\d{4}-\d{2}-\d{2}$'
        THEN
            RAISE EXCEPTION 'release_date_ranges 날짜 형식이 올바르지 않습니다'
                USING ERRCODE = '22023', DETAIL = '{"domain_code":"INVALID_SEARCH_INPUT"}';
        END IF;
        BEGIN
            v_from_date := (v_era->>'from')::DATE;
            v_to_date := (v_era->>'to')::DATE;
        EXCEPTION WHEN data_exception THEN
            RAISE EXCEPTION 'release_date_ranges 날짜가 존재하지 않습니다'
                USING ERRCODE = '22023', DETAIL = '{"domain_code":"INVALID_SEARCH_INPUT"}';
        END;
        IF v_from_date > v_to_date THEN
            RAISE EXCEPTION 'release_date_ranges의 from이 to보다 뒤입니다'
                USING ERRCODE = '22023', DETAIL = '{"domain_code":"INVALID_SEARCH_INPUT"}';
        END IF;
    END LOOP;

    -- ott_provider_ids/excluded_content_ids UUID 형식. jsonb_array_elements_text가 JSON null
    -- 원소를 SQL NULL로 바꿔 bare !~*가 NULL이 되므로, jsonb_array_elements + jsonb_typeof로
    -- 먼저 걸러 OR로 묶는다(위 group_option_id/selected_option_ids와 같은 이유).
    IF EXISTS (
            SELECT 1 FROM jsonb_array_elements(v_ott_raw) t
            WHERE jsonb_typeof(t) IS DISTINCT FROM 'string' OR (t #>> '{}') !~* '^[0-9a-f]{8}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{12}$'
        )
        OR EXISTS (
            SELECT 1 FROM jsonb_array_elements(v_excluded_raw) t
            WHERE jsonb_typeof(t) IS DISTINCT FROM 'string' OR (t #>> '{}') !~* '^[0-9a-f]{8}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{12}$'
        )
    THEN
        RAISE EXCEPTION 'ott_provider_ids/excluded_content_ids에 UUID가 아닌 값이 있습니다'
            USING ERRCODE = '22023', DETAIL = '{"domain_code":"INVALID_SEARCH_INPUT"}';
    END IF;

    -- ott_provider_ids/excluded_content_ids도 스키마의 uniqueItems다. UUID는 lower()로 정규화한
    -- 뒤 비교해 대소문자만 다른 같은 UUID도 중복으로 처리한다.
    IF (SELECT count(*) FROM jsonb_array_elements_text(v_ott_raw)) IS DISTINCT FROM
       (SELECT count(DISTINCT lower(x)) FROM jsonb_array_elements_text(v_ott_raw) x)
        OR (SELECT count(*) FROM jsonb_array_elements_text(v_excluded_raw)) IS DISTINCT FROM
           (SELECT count(DISTINCT lower(x)) FROM jsonb_array_elements_text(v_excluded_raw) x)
    THEN
        RAISE EXCEPTION 'ott_provider_ids/excluded_content_ids에 중복 원소가 있습니다'
            USING ERRCODE = '22023', DETAIL = '{"domain_code":"INVALID_SEARCH_INPUT"}';
    END IF;

    -- 2) 정책. 필요한 열만 읽고 비활성 정책은 거절한다(활성 전환은 AI/CN 운영 경로의 몫).
    -- V20: v1의 식(shift_scale_v1)을 쓰는 정책만 받는다. v2의 정책(rag-rerank-v2)은 vote_count_cap이
    -- 비어 있어, 확인 없이 쓰면 final_score가 null인 OK 응답이 나간다.
    SELECT policy_version, semantic_weight, quality_weight, vote_count_cap, is_active, cosine_transform
    INTO v_policy
    FROM rag.rerank_policies WHERE policy_version = v_policy_version;
    IF NOT FOUND OR NOT v_policy.is_active OR v_policy.cosine_transform IS DISTINCT FROM 'shift_scale_v1' THEN
        RAISE EXCEPTION 'policy_version을 찾을 수 없거나 비활성이거나 v1의 정책이 아닙니다'
            USING ERRCODE = '22023', DETAIL = '{"domain_code":"POLICY_VERSION_UNAVAILABLE"}';
    END IF;

    -- 3) genre_id가 실제로 존재하는지. 형식은 위에서 이미 검증했다.
    SELECT g_text INTO v_unknown_genre
    FROM jsonb_array_elements(v_groups) AS grp,
         LATERAL jsonb_array_elements_text((grp->'must_genre_ids') || (grp->'any_genre_ids')) AS g_text
    WHERE NOT EXISTS (SELECT 1 FROM catalog.genres WHERE genre_id = g_text::INTEGER)
    LIMIT 1;
    IF v_unknown_genre IS NOT NULL THEN
        RAISE EXCEPTION '알 수 없는 genre_id입니다'
            USING ERRCODE = '22023', DETAIL = '{"domain_code":"UNKNOWN_OR_INACTIVE_OPTION"}';
    END IF;

    -- 4) group_option_id/selected_option_ids 선택지 대조(02 정의서 3장 45행: 실제 활성 옵션/분류/
    --    매핑 버전 대조). UUID 형식은 위 루프에서 이미 확인했다. is_active(V1)와 is_available(V3,
    --    화면 "준비 중")은 다른 열이다 — 애니메이션(…0102)처럼 is_active=true인데 is_available=
    --    false인 분류가 있어 둘 다 봐야 한다(하나만 보면 "준비 중" 분류가 통과된다).
    FOR v_grp IN SELECT * FROM jsonb_array_elements(v_groups) LOOP
        IF NOT EXISTS (
            SELECT 1 FROM catalog.preference_options po
            WHERE po.option_id = (v_grp->>'group_option_id')::UUID AND po.kind = 'CONTENT_TYPE' AND po.is_active AND po.is_available
        ) THEN
            RAISE EXCEPTION 'group_option_id가 없거나 비활성/준비중이거나 CONTENT_TYPE이 아닙니다'
                USING ERRCODE = '22023', DETAIL = '{"domain_code":"UNKNOWN_OR_INACTIVE_OPTION"}';
        END IF;

        SELECT array_agg(DISTINCT sel::UUID) INTO v_selected_ids FROM jsonb_array_elements_text(v_grp->'selected_option_ids') sel;

        IF v_selected_ids IS NULL OR EXISTS (
            SELECT 1 FROM unnest(v_selected_ids) sel_id
            WHERE NOT EXISTS (
                SELECT 1 FROM catalog.preference_options po
                WHERE po.option_id = sel_id AND po.kind = 'GENRE' AND po.is_active AND po.is_available
                  AND po.parent_option_id = (v_grp->>'group_option_id')::UUID
            )
        ) THEN
            RAISE EXCEPTION 'selected_option_ids가 없거나 비활성/준비중이거나 GENRE가 아니거나 group_option_id의 하위가 아닙니다'
                USING ERRCODE = '22023', DETAIL = '{"domain_code":"UNKNOWN_OR_INACTIVE_OPTION"}';
        END IF;

        -- V16 snapshot is the authority for this version. A live seed update must not
        -- silently change the meaning of an already published mapping_version.
        SELECT media_types, must_genre_ids INTO v_group_rule
        FROM catalog.mapping_group_rules
        WHERE mapping_version = v_mapping_version
          AND group_option_id = (v_grp->>'group_option_id')::UUID;
        IF NOT FOUND OR to_jsonb(v_group_rule.media_types) IS DISTINCT FROM v_grp->'media_types'
                     OR to_jsonb(v_group_rule.must_genre_ids) IS DISTINCT FROM v_grp->'must_genre_ids' THEN
            RAISE EXCEPTION 'group rule differs from mapping snapshot'
                USING ERRCODE = '22023', DETAIL = '{"domain_code":"MAPPING_VERSION_MISMATCH"}';
        END IF;

        SELECT count(*) INTO v_rule_count
        FROM catalog.mapping_genre_rules
        WHERE mapping_version = v_mapping_version
          AND group_option_id = (v_grp->>'group_option_id')::UUID
          AND selected_option_id = ANY (v_selected_ids);
        IF v_rule_count <> cardinality(v_selected_ids) THEN
            RAISE EXCEPTION 'selected option differs from mapping snapshot'
                USING ERRCODE = '22023', DETAIL = '{"domain_code":"MAPPING_VERSION_MISMATCH"}';
        END IF;

        SELECT array_agg(DISTINCT genre_id ORDER BY genre_id) INTO v_actual_genres
        FROM catalog.mapping_genre_rules mgr
        CROSS JOIN LATERAL unnest(mgr.any_genre_ids) genre_id
        WHERE mgr.mapping_version = v_mapping_version
          AND mgr.group_option_id = (v_grp->>'group_option_id')::UUID
          AND mgr.selected_option_id = ANY (v_selected_ids);
        SELECT array_agg(DISTINCT (g::TEXT)::INTEGER ORDER BY (g::TEXT)::INTEGER) INTO v_given_genres
        FROM jsonb_array_elements(v_grp->'any_genre_ids') g;

        IF v_actual_genres IS DISTINCT FROM v_given_genres THEN
            RAISE EXCEPTION 'any_genre_ids가 selected_option_ids의 실제 장르 매핑과 다릅니다'
                USING ERRCODE = '22023', DETAIL = '{"domain_code":"MAPPING_VERSION_MISMATCH"}';
        END IF;
    END LOOP;

    SELECT array_agg(DISTINCT elem::UUID) INTO v_ott_ids FROM jsonb_array_elements_text(v_ott_raw) AS elem;
    SELECT array_agg(DISTINCT elem::UUID) INTO v_excluded_ids FROM jsonb_array_elements_text(v_excluded_raw) AS elem;

    IF v_ott_ids IS NOT NULL AND array_length(v_ott_ids, 1) > 0 THEN
        SELECT count(*) INTO v_active_ott_count
        FROM catalog.ott_providers WHERE ott_provider_id = ANY (v_ott_ids) AND is_active;
        IF v_active_ott_count = 0 THEN
            RAISE EXCEPTION '선택한 OTT가 모두 비활성입니다' USING ERRCODE = '22023', DETAIL = '{"domain_code":"NO_ACTIVE_SELECTED_PROVIDER"}';
        END IF;
    END IF;

    WITH candidates AS (
        SELECT c.content_id, c.media_type, c.vote_average, c.vote_count
        FROM catalog.contents c
        WHERE c.is_searchable
          AND (v_excluded_ids IS NULL OR NOT (c.content_id = ANY (v_excluded_ids)))
          AND (
              jsonb_array_length(v_groups) = 0
              OR EXISTS (
                  SELECT 1 FROM jsonb_array_elements(v_groups) AS grp
                  WHERE EXISTS (SELECT 1 FROM jsonb_array_elements_text(grp->'media_types') mt WHERE mt = c.media_type)
                    AND NOT EXISTS (
                        SELECT 1 FROM jsonb_array_elements_text(grp->'must_genre_ids') must_id
                        WHERE NOT EXISTS (
                            SELECT 1 FROM catalog.content_genres cg
                            WHERE cg.content_id = c.content_id AND cg.genre_id = must_id::INTEGER
                        )
                    )
                    AND EXISTS (
                        SELECT 1 FROM jsonb_array_elements_text(grp->'any_genre_ids') any_id
                        WHERE EXISTS (
                            SELECT 1 FROM catalog.content_genres cg
                            WHERE cg.content_id = c.content_id AND cg.genre_id = any_id::INTEGER
                        )
                    )
              )
          )
          AND (
              jsonb_array_length(v_eras) = 0
              OR (
                  c.initial_release_date IS NOT NULL
                  AND EXISTS (
                      SELECT 1 FROM jsonb_array_elements(v_eras) AS era
                      WHERE c.initial_release_date BETWEEN (era->>'from')::DATE AND (era->>'to')::DATE
                  )
              )
          )
          AND (
              v_ott_ids IS NULL OR array_length(v_ott_ids, 1) = 0
              OR EXISTS (
                  SELECT 1 FROM catalog.content_ott_availability a
                  JOIN catalog.ott_providers p ON p.ott_provider_id = a.ott_provider_id
                  WHERE a.content_id = c.content_id AND a.is_available AND p.is_active
                    AND a.ott_provider_id = ANY (v_ott_ids) AND a.region = v_region AND a.offer_type = v_offer_type
              )
          )
    ),
    scored AS (
        -- shift_scale_v1 해석: cosine distance[0,2] → semantic_score[1,0]. AI팀 확인 필요.
        -- search_path에 catalog를 넣지 않았으므로 <=> 연산자를 OPERATOR(catalog.<=>)로 수식한다.
        SELECT
            cd.content_id, cd.media_type,
            d.document_id, d.document_version,
            e.embedding_id, e.embedding_version,
            1 - ((e.embedding OPERATOR(catalog.<=>) p_query_embedding) / 2) AS semantic_score,
            (cd.vote_average / 10) * (least(cd.vote_count, v_policy.vote_count_cap)::numeric / v_policy.vote_count_cap) AS quality_score
        FROM candidates cd
        JOIN rag.content_search_documents d ON d.content_id = cd.content_id AND d.generation_status = 'completed'
        JOIN rag.content_embeddings e ON e.document_id = d.document_id AND e.is_active AND e.status = 'completed'
            AND e.embedding_model = v_profile->>'model'
            AND e.document_format = v_profile->>'document_format'
            AND e.task_type = v_profile->>'document_task'
    ),
    ranked AS (
        SELECT *, (v_policy.semantic_weight * semantic_score + v_policy.quality_weight * quality_score) AS final_score
        FROM scored
    ),
    top AS (
        SELECT * FROM ranked ORDER BY final_score DESC, content_id ASC LIMIT v_candidate_limit
    )
    SELECT jsonb_build_object(
        'contract_version', 'rag-search-v1',
        'status', 'OK',
        'items', coalesce(
            (SELECT jsonb_agg(jsonb_build_object(
                'content_id', content_id::text,
                'media_type', media_type,
                'semantic_score', semantic_score,
                'final_score', final_score,
                'document_id', document_id::text,
                'document_version', document_version,
                'embedding_id', embedding_id::text,
                'embedding_version', embedding_version
            ) ORDER BY final_score DESC, content_id ASC) FROM top),
            '[]'::jsonb
        ),
        'metadata', jsonb_build_object(
            'result_count', (SELECT count(*) FROM top),
            'mapping_version', v_mapping_version,
            'policy_version', v_policy.policy_version,
            'embedding_profile', v_profile
        )
    ) INTO v_result;

    RETURN v_result;
END $$;

DO $$
BEGIN
    EXECUTE format('REVOKE %I FROM %I',
        current_database() || '_rag_search_definer', current_user);
END $$;
