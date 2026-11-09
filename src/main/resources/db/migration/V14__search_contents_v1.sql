-- rag.search_contents_v1: recommend가 한 번 호출해 추천 후보를 받는 검색 함수.
-- 근거: ureka-docs db/erd-v1.1/02_검색함수_인터페이스_정의서.md, 검색함수_계약/*.
-- recommend PR#16(app/database.py)의 실제 호출 형식
--   SELECT rag.search_contents_v1($1::<VECTOR_SCHEMA>.vector, $2::jsonb)
-- 과 맞춘다. VECTOR_SCHEMA 기본값이 catalog이고, 이 레포의 Flyway 기본 스키마도 catalog라
-- vector 확장이 catalog에 설치돼 있다(V6 주석과 동일한 근거).
--
-- 설계 요약 ------------------------------------------------------------------------------
--
-- 1) 역할 구조(02 정의서 6장). SECURITY DEFINER 함수라 "최소 권한 전용 소유자"가 필요하다.
--    - <db>_rag_search_definer: 이 함수의 소유자, NOLOGIN. 꼭 필요한 표만 SELECT한다(아래
--      "1) 함수 소유자" 섹션의 GRANT 목록 참고). 어떤 LOGIN 계정에도 부여하지 않는다.
--    - <db>_recommend_search: 호출 역할, NOLOGIN. 함수 EXECUTE와 ::catalog.vector 캐스팅에
--      필요한 스키마 USAGE만 가진다. 표에는 어떤 권한도 없다.
--    - recommend가 실제로 로그인할 계정(비밀번호 있는 LOGIN 역할)은 이 Flyway 밖에서 환경별로
--      CN/DB 담당이 만들고 <db>_recommend_search 역할만 부여한다(V12의 ingest_writer와 같은
--      방식).
--
-- 2) 소유권 이전 순서. 함수를 만들고 PUBLIC EXECUTE를 회수하고 recommend 역할에 EXECUTE를 준
--    뒤에 소유권을 옮긴다. 이전 자체는 (a) 새 소유자에게 대상 스키마 CREATE를 잠깐 주고 (b) 지금
--    계정이 새 소유자로 SET할 수 있는 멤버십을 잠깐 받아서 ALTER FUNCTION ... OWNER TO를 실행한
--    뒤 (a)(b)를 모두 회수하는 순서다. 이 순서면 함수를 만든 계정이 소유자인 동안 ACL을 정리하므로,
--    슈퍼유저가 아니고 CREATEROLE만 있는 계정에서도 끝까지 동작한다(이 파일 끝의 비슈퍼유저
--    전제 설명 참고).
--
-- 3) search_path 고정. pg_catalog, pg_temp만 남기고 rag·catalog는 넣지 않는다. 함수 안의
--    모든 표·연산자를 스키마로 수식한다(예: catalog.vector_dims, OPERATOR(catalog.<=>)). 신뢰
--    하지 않는 스키마가 앞에 오면 내장 함수/연산자가 가로채질 수 있다는 지침(CREATE FUNCTION
--    보안절)을 따른다.
--
-- 4) 입력 검증 원칙. 잘못된 입력은 전부 SQLSTATE 22023 + DETAIL = JSON {"domain_code":"..."}
--    로 거절한다(recommend 어댑터가 DETAIL을 JSON으로 파싱해 domain_code로 분기한다. 02 정의서
--    5장). request.schema.json의 제약(type/required/additionalProperties/const/format/
--    minimum/minLength/uniqueItems 등)을 전부 검사하며, vector(1024) 함수 인자의 길이수식자처럼
--    PostgreSQL이 호출 경계에서 강제하지 않는 것은 직접 센다(catalog.vector_dims). JSON 타입·
--    형식 확인을 숫자/UUID/날짜 캐스트보다 먼저 해 계약 밖 SQLSTATE(22003/22P02/22008 등)가 새어
--    나가지 않게 한다. ->>'key'/jsonb_array_elements_text가 키 누락·JSON null을 SQL NULL로
--    바꾸는 자리는 jsonb_typeof(...) IS DISTINCT FROM(NULL-안전)으로 먼저 걸러, null이 조용히
--    검사를 통과하지 않게 한다. 선택지 대조를 통과한 정상 입력이 후보가 없을 때는 오류가 아니라
--    status=OK, 0건으로 응답한다.
--
-- 5) mapping_version/policy_version 규칙. v1은 활성 매핑 버전을 1개만 지원한다 — mapping_
--    version은 catalog.mapping_versions(이 migration이 만든다)의 활성 행과 대조한다(없거나
--    비활성이면 MAPPING_VERSION_MISMATCH). 활성 1개는 부분 고유 인덱스(catalog_mapping_
--    versions_one_active_idx)로 강제한다. 버전별 매핑 보관과 옛/새 버전 동시 지원은 V15
--    후속이다. policy_version은 rag.rerank_policies의 활성 행과 대조한다 — 없거나 비활성이면
--    POLICY_VERSION_UNAVAILABLE. filter_groups의 group_option_id/selected_option_ids는
--    catalog.preference_options(+preference_option_genres)의 실제 활성(is_active AND
--    is_available) 옵션/분류와 대조하고(UNKNOWN_OR_INACTIVE_OPTION), 전달된 any_genre_ids가
--    그 실제 장르 매핑과 다르면 MAPPING_VERSION_MISMATCH다.
--
--    V14가 보장하지 않는 것: media_types·must_genre_ids는 전달된 값의 형식·범위만 검사하고
--    DB 기준 분류 조건 표와는 대조하지 않는다(V15 분류 조건 표 후속).
--
-- MAPPING_VERSION_MISMATCH 중 recommend 매핑 파일 자체의 불일치, SEARCH_TIMEOUT·SEARCH_
-- UNAVAILABLE·CONTENT_MAPPING_INCONSISTENT는 02 정의서 5장상 recommend 어댑터/인프라 책임이라
-- 이 함수에서 다루지 않는다.
--
-- 점수 공식(semantic_score/final_score, shift_scale_v1 해석)과 policy_version 문자열
-- "rag-rerank-v1"은 AI팀 검색 담당이 확인했다(2026-11-10). 공식이나 가중치를 바꿀 때는 이
-- 값을 고치지 말고 새 policy_version을 발급해 rag.rerank_policies에 추가한다(기존 행은 그대로
-- 둔다 — 호출 중인 recommend가 쓰는 버전 문자열을 깨지 않기 위해서다).
--
-- 배열 길이 상한(filter_groups 20, release_date_ranges 20, ott_provider_ids 50,
-- excluded_content_ids 500, 묶음별 genre_id 50)은 비용 남용을 막는 1차 값이며 정확한 운영
-- 상한은 CN/DB 담당과 AI팀 검색 담당의 합의 대상이다. 실제 부하에서의 p95와 LOGIN 역할의 기본
-- statement_timeout은 CN/DB 담당의 후속 작업이다(recommend는 자신의 연결에서 매번
-- statement_timeout을 거는데, DB에 직접 접속하는 다른 경로는 그 설정에 기대지 않는다).

-- 0) 기준 표: catalog.mapping_versions ---------------------------------------------------
-- 선택지/상위 분류 해석 규칙의 버전(02 정의서 3장 mapping_version 행). ingest는 이 표에 쓰지
-- 않는다 — V12 ingest_writer에는 이 표를 포함하지 않는다.

CREATE TABLE catalog.mapping_versions (
    mapping_version TEXT PRIMARY KEY,
    is_active BOOLEAN NOT NULL,
    created_at TIMESTAMPTZ DEFAULT CURRENT_TIMESTAMP NOT NULL
);

-- v1은 활성 매핑 버전을 1개만 지원한다(설계 요약 5). WHERE is_active인 부분 고유 인덱스로
-- "활성 1개"를 DB가 강제한다 — 두 번째 활성 행을 INSERT/UPDATE하면 거절된다.
CREATE UNIQUE INDEX catalog_mapping_versions_one_active_idx ON catalog.mapping_versions ((true)) WHERE is_active;

INSERT INTO catalog.mapping_versions (mapping_version, is_active) VALUES ('genre-map-v1', true);

-- 1) 함수 소유자: 꼭 필요한 표만 SELECT -----------------------------------------------------
-- 기존 역할이 있는데 LOGIN 가능하면 이름이 충돌한 것이다 — 조용히 재사용하지 않고 멈춘다.

DO $$
DECLARE
    definer_owner TEXT := current_database() || '_rag_search_definer';
BEGIN
    IF EXISTS (SELECT 1 FROM pg_roles WHERE rolname = definer_owner) THEN
        IF (SELECT rolcanlogin FROM pg_roles WHERE rolname = definer_owner) THEN
            RAISE EXCEPTION '역할 %는 이미 있고 LOGIN 가능합니다. NOLOGIN 전용 역할 이름과 충돌합니다', definer_owner;
        END IF;
    ELSE
        EXECUTE format('CREATE ROLE %I NOLOGIN', definer_owner);
    END IF;

    EXECUTE format('GRANT USAGE ON SCHEMA catalog, rag TO %I', definer_owner);
    EXECUTE format(
        'GRANT SELECT ON catalog.contents, catalog.genres, catalog.content_genres, '
        || 'catalog.ott_providers, catalog.content_ott_availability, catalog.mapping_versions, '
        || 'catalog.preference_options, catalog.preference_option_genres TO %I', definer_owner);
    EXECUTE format('GRANT SELECT ON rag.content_search_documents, rag.content_embeddings, rag.rerank_policies TO %I', definer_owner);
END $$;

-- 2) 검색 함수 ---------------------------------------------------------------------------
-- 순서(Phase3 인계 3.5): metadata 필터 → 현재 문서/벡터 → 거리/버전 정책 재정렬 → UUID 후보 반환.
-- group_option_id/selected_option_ids는 02 정의서 3장이 "선택 출처" 감사용으로만 정의해 이 함수가
-- 쓰지 않는다. 실제 필터는 media_types/must_genre_ids/any_genre_ids/release_date_ranges로만 건다.
-- 이 함수는 migration을 실행하는 계정 소유로 만들어진다. 소유권은 맨 끝에서 옮긴다(위 설명 1번).

CREATE FUNCTION rag.search_contents_v1(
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
    SELECT policy_version, semantic_weight, quality_weight, vote_count_cap, is_active
    INTO v_policy
    FROM rag.rerank_policies WHERE policy_version = v_policy_version;
    IF NOT FOUND OR NOT v_policy.is_active THEN
        RAISE EXCEPTION 'policy_version을 찾을 수 없거나 비활성입니다'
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

        -- 전달된 any_genre_ids가 selected_option_ids의 실제 장르 매핑과 다르면 recommend 매핑
        -- 파일이 DB 기준값(preference_option_genres)과 어긋난 것이다 — MAPPING_VERSION_MISMATCH.
        SELECT array_agg(DISTINCT genre_id ORDER BY genre_id) INTO v_actual_genres
        FROM catalog.preference_option_genres WHERE option_id = ANY (v_selected_ids);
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

-- PUBLIC EXECUTE 회수와 recommend 역할의 EXECUTE 부여는 함수가 아직 migration 계정 소유일 때
-- 한다. 그래야 비슈퍼유저 계정도 ACL을 정리할 수 있다(위 설명 1번).

REVOKE ALL ON FUNCTION rag.search_contents_v1(catalog.vector, jsonb) FROM PUBLIC;

-- 3) recommend 전용 검색 역할: 함수 EXECUTE만 ------------------------------------------------
-- catalog에 USAGE가 필요한 건 recommend가 호출 SQL에서 ::catalog.vector로 캐스팅하기 때문이다
-- (recommend PR#16 app/database.py). 스키마 USAGE는 표 접근 권한을 주지 않는다 — 어떤 표에도
-- SELECT를 주지 않아 "표 직접 조회 거부"가 성립한다. ingest 스키마 USAGE는 주지 않는다.
-- 기존 역할이 있는데 LOGIN 가능하면 이름이 충돌한 것이다 — 조용히 재사용하지 않고 멈춘다.

DO $$
DECLARE
    caller TEXT := current_database() || '_recommend_search';
BEGIN
    IF EXISTS (SELECT 1 FROM pg_roles WHERE rolname = caller) THEN
        IF (SELECT rolcanlogin FROM pg_roles WHERE rolname = caller) THEN
            RAISE EXCEPTION '역할 %는 이미 있고 LOGIN 가능합니다. NOLOGIN 전용 역할 이름과 충돌합니다', caller;
        END IF;
    ELSE
        EXECUTE format('CREATE ROLE %I NOLOGIN', caller);
    END IF;

    EXECUTE format('GRANT CONNECT ON DATABASE %I TO %I', current_database(), caller);
    EXECUTE format('GRANT USAGE ON SCHEMA catalog, rag TO %I', caller);
    EXECUTE format('GRANT EXECUTE ON FUNCTION rag.search_contents_v1(catalog.vector, jsonb) TO %I', caller);
END $$;

-- 4) 소유권 이전 ---------------------------------------------------------------------------
-- ALTER FUNCTION ... OWNER TO는 (a) 지금 계정이 새 소유자 역할로 SET할 수 있는 멤버십이 있어야
-- 하고 (b) 새 소유자가 대상 스키마에 CREATE 권한이 있어야 한다(PostgreSQL ALTER FUNCTION 문서).
-- 둘 다 이 트랜잭션에서만 잠깐 주고 이전 뒤 바로 회수한다. INHERIT는 주지 않는다(SET만 필요).
--
-- 남는 권한: 이 역할을 처음 만든 계정(CREATEROLE 보유, PostgreSQL 16+)은 생성 시점에 해당 역할의
-- ADMIN OPTION을 pg_auth_members에 영구히 갖게 된다(여기서 주고 회수하는 임시 멤버십과는 별개
-- 행이다). ADMIN OPTION이 있으면 그 계정은 나중에 다시 자신에게 SET 권한을 부여할 수 있다. 이는
-- PostgreSQL의 역할 생성 규칙이라 이 migration이 되돌릴 수 없고, 운영에서는 역할 생성·관리를
-- 별도 관리자 계정으로 분리하는 것으로 완화한다. NonSuperuserMigrationTest가 이 잔여 상태를
-- pg_auth_members로 직접 확인한다.

DO $$
DECLARE
    definer_owner TEXT := current_database() || '_rag_search_definer';
BEGIN
    EXECUTE format('GRANT CREATE ON SCHEMA rag TO %I', definer_owner);
    EXECUTE format('GRANT %I TO %I WITH INHERIT FALSE, SET TRUE', definer_owner, current_user);
    EXECUTE format('ALTER FUNCTION rag.search_contents_v1(catalog.vector, jsonb) OWNER TO %I', definer_owner);
    EXECUTE format('REVOKE %I FROM %I', definer_owner, current_user);
    EXECUTE format('REVOKE CREATE ON SCHEMA rag FROM %I', definer_owner);
END $$;

-- 5) 재정렬 정책 1건 시드 -----------------------------------------------------------------
-- 가중치는 ERD 02 정의서 4장이 적은 "문서v1" 값(0.8500/0.1500/10000)이며 AI팀 검색 담당이
-- 확인했다(2026-11-10). policy_version 문자열("rag-rerank-v1")은 recommend 매핑 파일의
-- policyVersion과 반드시 같아야 한다. 공식이나 가중치를 바꿀 때는 이 행을 고치지 말고 새
-- policy_version을 발급해 추가한다.

INSERT INTO rag.rerank_policies (policy_version, cosine_transform, semantic_weight, quality_weight, vote_count_cap, is_active, description)
VALUES ('rag-rerank-v1', 'shift_scale_v1', 0.8500, 0.1500, 10000, true, '초기 정책(2026-11-10 AI팀 검색 담당 확인). 변경 시 새 버전 발급')
ON CONFLICT DO NOTHING;
