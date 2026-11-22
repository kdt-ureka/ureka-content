-- rag.search_contents_v2: 검색 전 조건, 유명작 후보, 취향 가산점을 한 번의 호출로 돌려주는 확장 검색 함수.
-- 근거: ureka-docs db/erd-v1.1/17_검색함수_v2_인터페이스_정의서.md, 검색함수_계약/v2/* (이슈 #48).
-- 아래 주석의 "N절"은 이 정의서의 절 번호다.
--
-- v1(rag.search_contents_v1, rag-search-v1, rag-rerank-v1)은 고치지 않는다. V14·V17의 함수 본문과
-- rag-rerank-v1 행은 그대로다.
--
-- 설계 요약 ------------------------------------------------------------------------------
--
-- 1) 역할 구조는 v1과 같다(V14 설계 요약 1). 소유자는 <db>_rag_search_definer, 호출자는
--    <db>_recommend_search이고 둘 다 V14가 만들었다. 이 파일은 새 함수가 읽는 표의 SELECT만 소유자
--    역할에 더하고, 호출자 역할에는 새 함수의 EXECUTE만 준다.
--
-- 2) 입력 검증(3절, 3.3절, 6절). 오류 형식은 v1과 같은 SQLSTATE 22023 + DETAIL {"domain_code":...}다.
--    JSON 타입을 먼저 보고 그 다음에 값을 본다. 타입 검사와 값 검사는 한 식에 OR로 묶지 않고 IF를
--    나눠서, 타입이 틀린 값에 캐스트나 jsonb_array_length가 먼저 실행되는 일이 없게 했다.
--    filters에 정의서 3.1절에 없는 키가 있으면 UNSUPPORTED_FILTER, 그 밖의 형식·범위·상한 오류는
--    INVALID_SEARCH_INPUT이다. 상한을 넘는 요청은 잘라 내지 않고 요청 전체를 거절한다.
--
-- 3) 한 문장, 같은 snapshot(2절, 4절). PL/pgSQL 함수는 READ COMMITTED에서 문장마다 새 snapshot을
--    잡는다. 그래서 검색 전 조건, 인지도의 분모, 관련도 후보, 유명작 후보, 반환 JSON을 SQL 한 문장으로
--    만든다. 두 후보 목록이 서로 다른 시점의 데이터를 보지 않게 하기 위해서다.
--
-- 4) TV 종류의 판정(3.1절)은 이 함수 안에 고정한다(MJ 결정, 2026-11-20). 표와 컬럼을 바꾸지 않아
--    ureka-ingest와 ureka-local에 영향이 없다. 판정은 media 조건과 반환의 tv_kind에 똑같이 쓴다.
--
-- 5) 재정렬 정책(4절). rag.rerank_policies를 고쳐 rag-rerank-v2의 가중치를 표에 저장한다(MJ 결정,
--    2026-11-20). 함수는 가중치를 표에서 읽는다. 정규화 방식과 유명작 점수의 식은 함수 본문에 있고,
--    방식을 구분하는 값은 cosine_transform = 'minmax_pool_v1'이다.
--
-- 6) kids_safe = true는 등급이 ALL인 작품만 통과시킨다(MJ 결정, 2026-11-20). 정의서는 등급을 확인할
--    수 없는 작품을 제외한다는 것만 정하고, 통과시킬 등급은 정하지 않았다.
--
-- 정의서에 적혀 있지 않아 이 구현이 정한 것(PR 본문에 같은 내용을 적는다) ------------------------
--   - 의미 유사도는 1 - cosine distance다. 최솟값·최댓값 정규화를 하므로 순서와 정규화 값은 v1의
--     shift_scale_v1(1 - distance / 2)을 써도 같다.
--   - 인지도 분모의 "검색 가능한 작품"은 catalog.contents.is_searchable인 작품이다.
--   - content_key는 catalog.content_external_ids에서 source가 정확히 'tmdb'(소문자)인 행으로만 만든다.
--     다른 출처의 번호는 쓰지 않는다. 출처가 다르면 같은 번호가 있을 수 있어, 다른 출처의 번호를 대신
--     쓰면 서로 다른 작품이 같은 content_key를 받기 때문이다(PR #49 리뷰에서 재현). 'tmdb' 행이 없는
--     작품은 content_key를 만들 수 없어 후보에서 뺀다.
--     대소문자를 구분해 비교하는 이유: 표의 유일 조건 UNIQUE (source, media_type, external_id)가
--     대소문자를 구분한다. 검색에서만 대소문자를 무시하면 'TMDB' 77번과 'tmdb' 77번이 둘 다 저장되고
--     둘 다 movie:77이 된다(PR #49 리뷰에서 재현). 저장과 같은 규칙으로 비교해야 이 유일 조건이
--     content_key의 유일성을 그대로 보장한다. 'TMDB'처럼 표기가 다른 행은 TMDB 출처로 보지 않는다.
--   - genres는 catalog.genres.name을 그대로 돌려준다.
--   - cast는 역할이 cast인 사람을 billing_order 순으로, crew는 영화는 director, TV는 creator 가운데
--     person_id가 가장 작은 한 명을 돌려준다. 해당 역할의 행이 없으면 null이다(recommend 확인,
--     PR #49 리뷰). TV 제작자는 지금 적재되지 않아 TV의 crew는 실제로는 null이다. 제작자 이름은
--     인물 조건의 대조 대상이 아니다(정의서 7절의 후속 작업).
--   - filters의 장르 ID와 preference.genre_ids는 형식만 검증하고 catalog.genres에 있는지는 보지 않는다
--     (정의서에 오류 코드가 없다). 없는 장르 ID는 어떤 작품과도 일치하지 않는다.
--   - kids_safe = false는 조건을 적용하지 않은 것으로 본다(applied_filters에 넣지 않는다).
--   - filter_evidence의 media 값은 조건이 movie·tv이면 작품의 media_type, series·variety이면 작품의
--     tv_kind다.
--
-- statement_timeout은 v1과 같이 함수 안에서 설정하지 않는다(V14 주석, CN/DB 담당의 후속 작업).

-- 1) 재정렬 정책 표: v2의 가중치를 담을 컬럼과 제약 -----------------------------------------
-- 기존 제약은 v1의 식에 맞춰져 있다(cosine_transform = 'shift_scale_v1', vote_count_cap 필수).
-- v1 행은 값과 뜻이 그대로이고, 새 제약은 v1 행이 지금 형태를 유지하도록 강제한다.
--
-- v1 함수는 정책의 식을 확인하지 않으므로, 이 표에 v2의 정책을 넣으면 v1 함수가 그 정책을 받아
-- final_score가 null인 응답을 낼 수 있다. V20이 v1 함수에 식 확인을 더해 이 경우를 거절한다.

ALTER TABLE rag.rerank_policies
    ADD COLUMN preference_weight NUMERIC(5,4),
    ADD COLUMN preference_genre_weight NUMERIC(5,4),
    ADD COLUMN preference_era_weight NUMERIC(5,4),
    ALTER COLUMN vote_count_cap DROP NOT NULL,
    DROP CONSTRAINT rerank_policies_cosine_transform_check,
    ADD CONSTRAINT rerank_policies_cosine_transform_check
        CHECK (cosine_transform IN ('shift_scale_v1', 'minmax_pool_v1')),
    ADD CONSTRAINT rerank_policies_formula_columns_check CHECK (
        (cosine_transform = 'shift_scale_v1'
            AND vote_count_cap IS NOT NULL
            AND preference_weight IS NULL AND preference_genre_weight IS NULL AND preference_era_weight IS NULL)
        OR
        (cosine_transform = 'minmax_pool_v1'
            AND vote_count_cap IS NULL
            AND preference_weight IS NOT NULL AND preference_weight BETWEEN 0 AND 1
            AND preference_genre_weight IS NOT NULL AND preference_genre_weight BETWEEN 0 AND 1
            AND preference_era_weight IS NOT NULL AND preference_era_weight BETWEEN 0 AND 1)
    );

COMMENT ON COLUMN rag.rerank_policies.cosine_transform IS
    'shift_scale_v1: v1의 식(1 - distance / 2). minmax_pool_v1: v2의 식(후보 풀 안에서 최솟값·최댓값 정규화)';
COMMENT ON COLUMN rag.rerank_policies.quality_weight IS
    'shift_scale_v1에서는 평점·투표 수 항의 가중치, minmax_pool_v1에서는 정규화 log(1 + vote_count) 항의 가중치';
COMMENT ON COLUMN rag.rerank_policies.vote_count_cap IS 'shift_scale_v1에서만 쓴다. minmax_pool_v1에서는 NULL';
COMMENT ON COLUMN rag.rerank_policies.preference_weight IS 'minmax_pool_v1에서만 쓴다. 취향 항의 가중치';
COMMENT ON COLUMN rag.rerank_policies.preference_genre_weight IS 'minmax_pool_v1에서만 쓴다. 취향 안에서 장르 일치의 비율';
COMMENT ON COLUMN rag.rerank_policies.preference_era_weight IS 'minmax_pool_v1에서만 쓴다. 취향 안에서 시대 일치의 비율';

-- V6의 rag_one_active_policy_uq는 활성 정책을 표 전체에서 하나로 제한한다. recommend가 v2로 전환하기
-- 전까지 v1과 v2가 함께 호출되므로 rag-rerank-v1과 rag-rerank-v2가 동시에 활성이어야 한다. 그래서
-- "식(cosine_transform)마다 활성 정책 하나"로 바꾼다. v1 함수는 여전히 활성인 행만 받는다.
DROP INDEX rag.rag_one_active_policy_uq;
CREATE UNIQUE INDEX rag_one_active_policy_per_formula_uq ON rag.rerank_policies (cosine_transform) WHERE is_active;

-- 가중치는 오케스트레이션 4절과 정의서 4절의 값이다. 같은 이름의 행이 이미 있으면 조용히 건너뛰지 않고
-- 실패한다(값이 다른 행을 v2의 정책으로 쓰게 되는 일을 막는다).
INSERT INTO rag.rerank_policies
    (policy_version, cosine_transform, semantic_weight, quality_weight, vote_count_cap,
     preference_weight, preference_genre_weight, preference_era_weight, is_active, description)
VALUES ('rag-rerank-v2', 'minmax_pool_v1', 0.8500, 0.1500, NULL, 0.2000, 0.7000, 0.3000, true,
        '검색 함수 v2의 정책(ureka-docs 17 정의서 4절). 변경 시 새 버전 발급');

-- 2) 함수 소유자: 새 함수가 읽는 표의 SELECT ------------------------------------------------
-- V14·V17이 준 표(contents, genres, content_genres, ott_providers, content_ott_availability,
-- mapping_versions, preference_options, preference_option_genres, mapping_group_rules,
-- mapping_genre_rules, rag의 세 표)에 아래 여섯 표를 더한다. 쓰기 권한은 주지 않는다.

DO $$
BEGIN
    EXECUTE format(
        'GRANT SELECT ON catalog.movie_details, catalog.tv_series_details, catalog.content_credits, '
        || 'catalog.people, catalog.content_countries, catalog.content_external_ids TO %I',
        current_database() || '_rag_search_definer');
END $$;

-- 3) 검색 함수 ---------------------------------------------------------------------------
-- 이 함수는 migration을 실행하는 계정 소유로 만들어지고, 소유권은 맨 끝에서 옮긴다(V14와 같은 순서).

CREATE FUNCTION rag.search_contents_v2(
    p_query_embedding catalog.vector(1024),
    p_spec jsonb
) RETURNS jsonb
    LANGUAGE plpgsql SECURITY DEFINER SET search_path = pg_catalog, pg_temp AS $$
DECLARE
    c_invalid          CONSTANT TEXT := '{"domain_code":"INVALID_SEARCH_INPUT"}';
    c_uuid             CONSTANT TEXT := '^[0-9a-f]{8}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{12}$';
    -- 정의서 3.1절의 조건 17개. 이 목록에 없는 filters의 키는 UNSUPPORTED_FILTER다.
    c_filter_keys      CONSTANT TEXT[] := ARRAY[
        'media', 'genres_any', 'genres_all', 'genres_none', 'runtime_min', 'runtime_max', 'kids_safe',
        'rating_max', 'countries', 'languages', 'release_year_min', 'release_year_max', 'seasons_min',
        'seasons_max', 'episodes_min', 'episodes_max', 'people'];
    -- metadata.capabilities.filters: 이 함수가 지원하는 조건의 이름(위 17개 + v1에서 온 4개).
    c_capabilities     CONSTANT TEXT[] := ARRAY[
        'countries', 'episodes_max', 'episodes_min', 'excluded_content_ids', 'filter_groups', 'genres_all',
        'genres_any', 'genres_none', 'kids_safe', 'languages', 'media', 'ott_provider_ids', 'people',
        'rating_max', 'release_date_ranges', 'release_year_max', 'release_year_min', 'runtime_max',
        'runtime_min', 'seasons_max', 'seasons_min'];

    v_mapping_version  TEXT := p_spec->>'mapping_version';
    v_policy_version   TEXT := p_spec->>'policy_version';
    v_profile          JSONB := p_spec->'embedding_profile';
    v_region           TEXT := p_spec->>'region';
    v_offer_type       TEXT := p_spec->>'offer_type';
    -- filter_groups/ott_provider_ids/excluded_content_ids/filters/preference는 계약상 필수라 누락을
    -- 빈 값으로 바꾸지 않는다. release_date_ranges만 선택이다(v1과 같음).
    v_groups           JSONB := p_spec->'filter_groups';
    v_eras             JSONB := coalesce(p_spec->'release_date_ranges', '[]'::jsonb);
    v_ott_raw          JSONB := p_spec->'ott_provider_ids';
    v_excluded_raw     JSONB := p_spec->'excluded_content_ids';
    v_filters          JSONB := p_spec->'filters';
    v_pref             JSONB := p_spec->'preference';
    v_pref_eras        JSONB;
    v_relevance_limit  INTEGER;
    v_famous_limit     INTEGER;
    v_norm             DOUBLE PRECISION;

    -- 검증에 쓰는 임시 값
    v_key              TEXT;
    v_val              JSONB;
    v_idx              INTEGER;
    v_grp              JSONB;
    v_era              JSONB;
    v_from_date        DATE;
    v_to_date          DATE;
    v_selected_ids     UUID[];
    v_given_genres     INTEGER[];
    v_actual_genres    INTEGER[];
    v_group_rule       RECORD;
    v_rule_count       INTEGER;
    v_unknown_genre    TEXT;
    v_active_ott_count BIGINT;
    v_policy           RECORD;
    c_int_keys         CONSTANT TEXT[] := ARRAY['runtime_min', 'runtime_max', 'release_year_min', 'release_year_max',
                                                'seasons_min', 'seasons_max', 'episodes_min', 'episodes_max'];
    c_int_lo           CONSTANT INTEGER[] := ARRAY[0, 0, 1, 1, 0, 0, 0, 0];
    c_int_hi           CONSTANT INTEGER[] := ARRAY[600, 600, 9999, 9999, 100, 100, 10000, 10000];

    -- 검증을 통과한 조건
    v_media            TEXT;
    v_g_any            INTEGER[];
    v_g_all            INTEGER[];
    v_g_none           INTEGER[];
    v_rt_min           INTEGER;
    v_rt_max           INTEGER;
    v_year_min         INTEGER;
    v_year_max         INTEGER;
    v_seasons_min      INTEGER;
    v_seasons_max      INTEGER;
    v_episodes_min     INTEGER;
    v_episodes_max     INTEGER;
    v_kids             BOOLEAN := false;
    v_rating_max       TEXT;
    v_rating_max_rank  INTEGER;
    v_countries        TEXT[];
    v_languages        TEXT[];
    v_people_raw       TEXT[];
    v_people_norm      TEXT[];
    v_ott_ids          UUID[];
    v_excluded_ids     UUID[];
    v_has_groups       BOOLEAN;
    v_has_eras         BOOLEAN;
    v_has_ott          BOOLEAN;
    v_has_excluded     BOOLEAN;
    v_pref_genres      INTEGER[];
    v_genre_on         BOOLEAN;
    v_era_on           BOOLEAN;
    v_applied          TEXT[] := '{}';

    -- 정책의 가중치
    v_w_sem            DOUBLE PRECISION;
    v_w_pop            DOUBLE PRECISION;
    v_w_pref           DOUBLE PRECISION;
    v_w_genre          DOUBLE PRECISION;
    v_w_era            DOUBLE PRECISION;

    v_result           JSONB;
BEGIN
    -- 0) p_spec 전체 크기(64KB)를 다른 검증보다 먼저 본다(3.3절). 필드별 상한 안에 있어도 전체 크기를
    --    넘으면 여기서 거절된다.
    IF octet_length(p_spec::TEXT) > 65536 THEN
        RAISE EXCEPTION 'p_spec이 64KB를 넘습니다' USING ERRCODE = '22023', DETAIL = c_invalid;
    END IF;

    IF jsonb_typeof(p_spec) IS DISTINCT FROM 'object' THEN
        RAISE EXCEPTION 'p_spec이 JSON object가 아닙니다' USING ERRCODE = '22023', DETAIL = c_invalid;
    END IF;
    IF EXISTS (
        SELECT 1 FROM jsonb_object_keys(p_spec) k
        WHERE k NOT IN (
            'contract_version', 'mapping_version', 'policy_version', 'embedding_profile', 'filter_groups',
            'filters', 'release_date_ranges', 'ott_provider_ids', 'excluded_content_ids', 'preference',
            'region', 'offer_type', 'relevance_limit', 'famous_limit'
        )
    ) THEN
        RAISE EXCEPTION 'p_spec에 허용되지 않은 키가 있습니다' USING ERRCODE = '22023', DETAIL = c_invalid;
    END IF;

    -- 1) 질의 벡터. v1과 같은 검사다(차원을 직접 세고, norm은 double precision으로 올려 계산).
    IF catalog.vector_dims(p_query_embedding) IS DISTINCT FROM 1024 THEN
        RAISE EXCEPTION '질의 벡터 차원이 1024가 아닙니다' USING ERRCODE = '22023', DETAIL = c_invalid;
    END IF;
    SELECT sqrt(sum((x::double precision) * (x::double precision))) INTO v_norm
    FROM unnest(p_query_embedding::real[]) AS x;
    IF v_norm IS NULL OR abs(v_norm - 1) > 0.01 THEN
        RAISE EXCEPTION '질의 벡터의 L2 norm이 1에 가깝지 않습니다' USING ERRCODE = '22023', DETAIL = c_invalid;
    END IF;

    -- 2) 최상위 값의 형식
    IF p_spec->>'contract_version' IS DISTINCT FROM 'rag-search-v2' THEN
        RAISE EXCEPTION 'contract_version을 지원하지 않습니다' USING ERRCODE = '22023', DETAIL = c_invalid;
    END IF;
    IF v_region IS DISTINCT FROM 'KR' THEN
        RAISE EXCEPTION 'region을 지원하지 않습니다' USING ERRCODE = '22023', DETAIL = c_invalid;
    END IF;
    IF v_offer_type IS DISTINCT FROM 'flatrate' THEN
        RAISE EXCEPTION 'offer_type을 지원하지 않습니다' USING ERRCODE = '22023', DETAIL = c_invalid;
    END IF;

    -- relevance_limit(1~100), famous_limit(0~100). 자릿수를 먼저 제한해 ::INTEGER 캐스트가 22003으로
    -- 넘치지 않게 한다(v1의 candidate_limit과 같은 이유).
    IF jsonb_typeof(p_spec->'relevance_limit') IS DISTINCT FROM 'number'
        OR jsonb_typeof(p_spec->'famous_limit') IS DISTINCT FROM 'number' THEN
        RAISE EXCEPTION 'relevance_limit/famous_limit이 숫자가 아닙니다' USING ERRCODE = '22023', DETAIL = c_invalid;
    END IF;
    IF (p_spec->>'relevance_limit') !~ '^[0-9]{1,3}$' OR (p_spec->>'famous_limit') !~ '^[0-9]{1,3}$' THEN
        RAISE EXCEPTION 'relevance_limit/famous_limit이 정수가 아니거나 자릿수가 너무 많습니다'
            USING ERRCODE = '22023', DETAIL = c_invalid;
    END IF;
    v_relevance_limit := (p_spec->>'relevance_limit')::INTEGER;
    v_famous_limit := (p_spec->>'famous_limit')::INTEGER;
    IF v_relevance_limit < 1 OR v_relevance_limit > 100 OR v_famous_limit > 100 THEN
        RAISE EXCEPTION 'relevance_limit(1~100)/famous_limit(0~100)이 허용 범위를 벗어났습니다'
            USING ERRCODE = '22023', DETAIL = c_invalid;
    END IF;

    -- mapping_version/policy_version: 문자열, 공백만은 안 됨, 100자 이하(3.3절). 값 대조는 형식 다음이다.
    IF jsonb_typeof(p_spec->'mapping_version') IS DISTINCT FROM 'string' OR btrim(v_mapping_version) = ''
        OR char_length(v_mapping_version) > 100 THEN
        RAISE EXCEPTION 'mapping_version이 없거나 문자열이 아니거나 100자를 넘습니다'
            USING ERRCODE = '22023', DETAIL = c_invalid;
    END IF;
    IF jsonb_typeof(p_spec->'policy_version') IS DISTINCT FROM 'string' OR btrim(v_policy_version) = ''
        OR char_length(v_policy_version) > 100 THEN
        RAISE EXCEPTION 'policy_version이 없거나 문자열이 아니거나 100자를 넘습니다'
            USING ERRCODE = '22023', DETAIL = c_invalid;
    END IF;
    IF NOT EXISTS (SELECT 1 FROM catalog.mapping_versions WHERE mapping_version = v_mapping_version AND is_active) THEN
        RAISE EXCEPTION 'mapping_version이 없거나 비활성입니다'
            USING ERRCODE = '22023', DETAIL = '{"domain_code":"MAPPING_VERSION_MISMATCH"}';
    END IF;

    -- embedding_profile: v1과 같은 검사
    IF jsonb_typeof(v_profile) IS DISTINCT FROM 'object' THEN
        RAISE EXCEPTION 'embedding_profile이 JSON object가 아닙니다' USING ERRCODE = '22023', DETAIL = c_invalid;
    END IF;
    IF EXISTS (
        SELECT 1 FROM jsonb_object_keys(v_profile) k
        WHERE k NOT IN ('model', 'dimension', 'document_format', 'query_task', 'document_task')
    ) THEN
        RAISE EXCEPTION 'embedding_profile에 허용되지 않은 키가 있습니다' USING ERRCODE = '22023', DETAIL = c_invalid;
    END IF;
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

    -- 3) 최상위 배열과 object의 타입, 그 다음에 길이 상한(3.3절)
    IF jsonb_typeof(v_groups) IS DISTINCT FROM 'array'
        OR jsonb_typeof(v_eras) IS DISTINCT FROM 'array'
        OR jsonb_typeof(v_ott_raw) IS DISTINCT FROM 'array'
        OR jsonb_typeof(v_excluded_raw) IS DISTINCT FROM 'array'
    THEN
        RAISE EXCEPTION 'filter_groups/release_date_ranges/ott_provider_ids/excluded_content_ids는 배열이어야 합니다'
            USING ERRCODE = '22023', DETAIL = c_invalid;
    END IF;
    IF jsonb_typeof(v_filters) IS DISTINCT FROM 'object' OR jsonb_typeof(v_pref) IS DISTINCT FROM 'object' THEN
        RAISE EXCEPTION 'filters/preference는 object여야 합니다' USING ERRCODE = '22023', DETAIL = c_invalid;
    END IF;
    IF jsonb_array_length(v_groups) > 20
        OR jsonb_array_length(v_eras) > 100
        OR jsonb_array_length(v_ott_raw) > 100
        OR jsonb_array_length(v_excluded_raw) > 1000
    THEN
        RAISE EXCEPTION '배열 길이가 상한을 벗어났습니다' USING ERRCODE = '22023', DETAIL = c_invalid;
    END IF;

    -- 4) filter_groups 원소(v1과 같은 형식, selected_option_ids 100개 상한 추가)
    FOR v_grp IN SELECT * FROM jsonb_array_elements(v_groups) LOOP
        IF jsonb_typeof(v_grp) IS DISTINCT FROM 'object' THEN
            RAISE EXCEPTION 'filter_groups 원소가 object가 아닙니다' USING ERRCODE = '22023', DETAIL = c_invalid;
        END IF;
        IF EXISTS (
            SELECT 1 FROM jsonb_object_keys(v_grp) k
            WHERE k NOT IN ('group_option_id', 'selected_option_ids', 'media_types', 'must_genre_ids', 'any_genre_ids')
        ) THEN
            RAISE EXCEPTION 'filter_groups 원소에 허용되지 않은 키가 있습니다' USING ERRCODE = '22023', DETAIL = c_invalid;
        END IF;
        IF jsonb_typeof(v_grp->'group_option_id') IS DISTINCT FROM 'string' THEN
            RAISE EXCEPTION 'group_option_id가 없거나 문자열이 아닙니다' USING ERRCODE = '22023', DETAIL = c_invalid;
        END IF;
        IF (v_grp->>'group_option_id') !~* c_uuid THEN
            RAISE EXCEPTION 'group_option_id가 UUID 형식이 아닙니다' USING ERRCODE = '22023', DETAIL = c_invalid;
        END IF;
        IF jsonb_typeof(v_grp->'selected_option_ids') IS DISTINCT FROM 'array'
            OR jsonb_typeof(v_grp->'media_types') IS DISTINCT FROM 'array'
            OR jsonb_typeof(v_grp->'must_genre_ids') IS DISTINCT FROM 'array'
            OR jsonb_typeof(v_grp->'any_genre_ids') IS DISTINCT FROM 'array'
        THEN
            RAISE EXCEPTION 'filter_groups 원소의 배열 필드가 없거나 배열이 아닙니다'
                USING ERRCODE = '22023', DETAIL = c_invalid;
        END IF;
        -- 빈 selected_option_ids는 선택지가 하나도 없다는 뜻이라 형식 오류로 먼저 거절한다(v1과 같음).
        IF jsonb_array_length(v_grp->'selected_option_ids') = 0
            OR jsonb_array_length(v_grp->'selected_option_ids') > 100
            OR jsonb_array_length(v_grp->'media_types') NOT BETWEEN 1 AND 2
            OR jsonb_array_length(v_grp->'any_genre_ids') = 0
            OR jsonb_array_length(v_grp->'any_genre_ids') > 50
            OR jsonb_array_length(v_grp->'must_genre_ids') > 50
        THEN
            RAISE EXCEPTION 'filter_groups 원소의 배열 길이가 계약과 다릅니다' USING ERRCODE = '22023', DETAIL = c_invalid;
        END IF;
        IF EXISTS (SELECT 1 FROM jsonb_array_elements(v_grp->'selected_option_ids') sel
                   WHERE jsonb_typeof(sel) IS DISTINCT FROM 'string') THEN
            RAISE EXCEPTION 'selected_option_ids에 문자열이 아닌 값이 있습니다' USING ERRCODE = '22023', DETAIL = c_invalid;
        END IF;
        IF EXISTS (SELECT 1 FROM jsonb_array_elements_text(v_grp->'selected_option_ids') sel WHERE sel !~* c_uuid)
            OR (SELECT count(*) FROM jsonb_array_elements_text(v_grp->'selected_option_ids')) IS DISTINCT FROM
               (SELECT count(DISTINCT lower(x)) FROM jsonb_array_elements_text(v_grp->'selected_option_ids') x)
        THEN
            RAISE EXCEPTION 'selected_option_ids가 UUID 배열이 아니거나 중복 원소가 있습니다'
                USING ERRCODE = '22023', DETAIL = c_invalid;
        END IF;
        -- media_types: jsonb 값 자체를 비교한다. JSON null은 jsonb 'null'이라 NOT IN이 TRUE를 낸다.
        IF EXISTS (SELECT 1 FROM jsonb_array_elements(v_grp->'media_types') mt
                   WHERE mt NOT IN ('"movie"'::jsonb, '"tv"'::jsonb))
            OR (SELECT count(*) FROM jsonb_array_elements(v_grp->'media_types')) IS DISTINCT FROM
               (SELECT count(DISTINCT x) FROM jsonb_array_elements(v_grp->'media_types') x)
        THEN
            RAISE EXCEPTION 'media_types가 계약과 다릅니다' USING ERRCODE = '22023', DETAIL = c_invalid;
        END IF;
        IF EXISTS (
            SELECT 1 FROM jsonb_array_elements((v_grp->'must_genre_ids') || (v_grp->'any_genre_ids')) g
            WHERE jsonb_typeof(g) IS DISTINCT FROM 'number'
        ) THEN
            RAISE EXCEPTION 'genre_id가 숫자가 아닙니다' USING ERRCODE = '22023', DETAIL = c_invalid;
        END IF;
        IF EXISTS (
            SELECT 1 FROM jsonb_array_elements_text((v_grp->'must_genre_ids') || (v_grp->'any_genre_ids')) g
            WHERE g !~ '^[1-9][0-9]{0,8}$'
        )
            OR (SELECT count(*) FROM jsonb_array_elements_text(v_grp->'any_genre_ids')) IS DISTINCT FROM
               (SELECT count(DISTINCT x) FROM jsonb_array_elements_text(v_grp->'any_genre_ids') x)
            OR (SELECT count(*) FROM jsonb_array_elements_text(v_grp->'must_genre_ids')) IS DISTINCT FROM
               (SELECT count(DISTINCT x) FROM jsonb_array_elements_text(v_grp->'must_genre_ids') x)
        THEN
            RAISE EXCEPTION 'genre_id가 1 이상의 정수가 아니거나 중복 원소가 있습니다'
                USING ERRCODE = '22023', DETAIL = c_invalid;
        END IF;
    END LOOP;

    -- 5) ott_provider_ids/excluded_content_ids: UUID 문자열, 중복 없음
    IF EXISTS (SELECT 1 FROM jsonb_array_elements(v_ott_raw || v_excluded_raw) t
               WHERE jsonb_typeof(t) IS DISTINCT FROM 'string') THEN
        RAISE EXCEPTION 'ott_provider_ids/excluded_content_ids에 문자열이 아닌 값이 있습니다'
            USING ERRCODE = '22023', DETAIL = c_invalid;
    END IF;
    IF EXISTS (SELECT 1 FROM jsonb_array_elements_text(v_ott_raw || v_excluded_raw) t WHERE t !~* c_uuid) THEN
        RAISE EXCEPTION 'ott_provider_ids/excluded_content_ids에 UUID가 아닌 값이 있습니다'
            USING ERRCODE = '22023', DETAIL = c_invalid;
    END IF;
    IF (SELECT count(*) FROM jsonb_array_elements_text(v_ott_raw)) IS DISTINCT FROM
       (SELECT count(DISTINCT lower(x)) FROM jsonb_array_elements_text(v_ott_raw) x)
        OR (SELECT count(*) FROM jsonb_array_elements_text(v_excluded_raw)) IS DISTINCT FROM
           (SELECT count(DISTINCT lower(x)) FROM jsonb_array_elements_text(v_excluded_raw) x)
    THEN
        RAISE EXCEPTION 'ott_provider_ids/excluded_content_ids에 중복 원소가 있습니다'
            USING ERRCODE = '22023', DETAIL = c_invalid;
    END IF;

    -- 6) filters(3.1절). 지원하지 않는 키를 가장 먼저 본다. 조건을 조용히 무시하면 조건이 빠진 결과가
    --    정상 결과처럼 나가기 때문이다.
    IF EXISTS (SELECT 1 FROM jsonb_object_keys(v_filters) k WHERE k <> ALL (c_filter_keys)) THEN
        RAISE EXCEPTION 'filters에 지원하지 않는 조건이 있습니다'
            USING ERRCODE = '22023', DETAIL = '{"domain_code":"UNSUPPORTED_FILTER"}';
    END IF;

    IF v_filters ? 'media' THEN
        IF jsonb_typeof(v_filters->'media') IS DISTINCT FROM 'string' THEN
            RAISE EXCEPTION 'filters.media가 문자열이 아닙니다' USING ERRCODE = '22023', DETAIL = c_invalid;
        END IF;
        v_media := v_filters->>'media';
        IF v_media NOT IN ('movie', 'tv', 'series', 'variety') THEN
            RAISE EXCEPTION 'filters.media 값을 지원하지 않습니다' USING ERRCODE = '22023', DETAIL = c_invalid;
        END IF;
        v_applied := v_applied || 'media'::TEXT;
    END IF;

    -- 장르 조건 3종: 1~100개, 1 이상의 정수, 중복 없음. 빈 배열은 거절한다(어댑터가 생략하고 호출한다).
    FOREACH v_key IN ARRAY ARRAY['genres_any', 'genres_all', 'genres_none'] LOOP
        CONTINUE WHEN NOT v_filters ? v_key;
        v_val := v_filters->v_key;
        IF jsonb_typeof(v_val) IS DISTINCT FROM 'array' THEN
            RAISE EXCEPTION 'filters.%가 배열이 아닙니다', v_key USING ERRCODE = '22023', DETAIL = c_invalid;
        END IF;
        IF jsonb_array_length(v_val) NOT BETWEEN 1 AND 100 THEN
            RAISE EXCEPTION 'filters.%의 길이가 1~100을 벗어났습니다', v_key USING ERRCODE = '22023', DETAIL = c_invalid;
        END IF;
        IF EXISTS (SELECT 1 FROM jsonb_array_elements(v_val) g WHERE jsonb_typeof(g) IS DISTINCT FROM 'number') THEN
            RAISE EXCEPTION 'filters.%에 숫자가 아닌 값이 있습니다', v_key USING ERRCODE = '22023', DETAIL = c_invalid;
        END IF;
        IF EXISTS (SELECT 1 FROM jsonb_array_elements_text(v_val) g WHERE g !~ '^[1-9][0-9]{0,8}$')
            OR (SELECT count(*) FROM jsonb_array_elements_text(v_val)) IS DISTINCT FROM
               (SELECT count(DISTINCT x) FROM jsonb_array_elements_text(v_val) x)
        THEN
            RAISE EXCEPTION 'filters.%에 1 이상의 정수가 아닌 값이나 중복 원소가 있습니다', v_key
                USING ERRCODE = '22023', DETAIL = c_invalid;
        END IF;
        v_applied := v_applied || v_key;
    END LOOP;
    IF v_filters ? 'genres_any' THEN
        v_g_any := ARRAY(SELECT g::INTEGER FROM jsonb_array_elements_text(v_filters->'genres_any') g);
    END IF;
    IF v_filters ? 'genres_all' THEN
        v_g_all := ARRAY(SELECT g::INTEGER FROM jsonb_array_elements_text(v_filters->'genres_all') g);
    END IF;
    IF v_filters ? 'genres_none' THEN
        v_g_none := ARRAY(SELECT g::INTEGER FROM jsonb_array_elements_text(v_filters->'genres_none') g);
    END IF;

    -- 정수 조건 8종. 자릿수를 5자리로 먼저 제한한 뒤 범위를 본다.
    FOR v_idx IN 1 .. array_length(c_int_keys, 1) LOOP
        v_key := c_int_keys[v_idx];
        CONTINUE WHEN NOT v_filters ? v_key;
        IF jsonb_typeof(v_filters->v_key) IS DISTINCT FROM 'number' THEN
            RAISE EXCEPTION 'filters.%가 숫자가 아닙니다', v_key USING ERRCODE = '22023', DETAIL = c_invalid;
        END IF;
        IF (v_filters->>v_key) !~ '^[0-9]{1,5}$' THEN
            RAISE EXCEPTION 'filters.%가 정수가 아니거나 자릿수가 너무 많습니다', v_key
                USING ERRCODE = '22023', DETAIL = c_invalid;
        END IF;
        IF (v_filters->>v_key)::INTEGER NOT BETWEEN c_int_lo[v_idx] AND c_int_hi[v_idx] THEN
            RAISE EXCEPTION 'filters.%가 허용 범위(%~%)를 벗어났습니다', v_key, c_int_lo[v_idx], c_int_hi[v_idx]
                USING ERRCODE = '22023', DETAIL = c_invalid;
        END IF;
        v_applied := v_applied || v_key;
    END LOOP;
    v_rt_min := (v_filters->>'runtime_min')::INTEGER;
    v_rt_max := (v_filters->>'runtime_max')::INTEGER;
    v_year_min := (v_filters->>'release_year_min')::INTEGER;
    v_year_max := (v_filters->>'release_year_max')::INTEGER;
    v_seasons_min := (v_filters->>'seasons_min')::INTEGER;
    v_seasons_max := (v_filters->>'seasons_max')::INTEGER;
    v_episodes_min := (v_filters->>'episodes_min')::INTEGER;
    v_episodes_max := (v_filters->>'episodes_max')::INTEGER;
    IF v_rt_min > v_rt_max OR v_year_min > v_year_max OR v_seasons_min > v_seasons_max
        OR v_episodes_min > v_episodes_max THEN
        RAISE EXCEPTION 'filters의 최소값이 최대값보다 큽니다' USING ERRCODE = '22023', DETAIL = c_invalid;
    END IF;

    IF v_filters ? 'kids_safe' THEN
        IF jsonb_typeof(v_filters->'kids_safe') IS DISTINCT FROM 'boolean' THEN
            RAISE EXCEPTION 'filters.kids_safe가 boolean이 아닙니다' USING ERRCODE = '22023', DETAIL = c_invalid;
        END IF;
        v_kids := (v_filters->>'kids_safe')::BOOLEAN;
        IF v_kids THEN
            v_applied := v_applied || 'kids_safe'::TEXT;
        END IF;
    END IF;
    IF v_filters ? 'rating_max' THEN
        IF jsonb_typeof(v_filters->'rating_max') IS DISTINCT FROM 'string' THEN
            RAISE EXCEPTION 'filters.rating_max가 문자열이 아닙니다' USING ERRCODE = '22023', DETAIL = c_invalid;
        END IF;
        v_rating_max := v_filters->>'rating_max';
        v_rating_max_rank := array_position(ARRAY['ALL', '12', '15', '19'], v_rating_max);
        IF v_rating_max_rank IS NULL THEN
            RAISE EXCEPTION 'filters.rating_max 값을 지원하지 않습니다' USING ERRCODE = '22023', DETAIL = c_invalid;
        END IF;
        v_applied := v_applied || 'rating_max'::TEXT;
    END IF;

    -- 문자열 배열 조건 3종: 1~100개, 문자열, 형식, 중복 없음
    FOREACH v_key IN ARRAY ARRAY['countries', 'languages', 'people'] LOOP
        CONTINUE WHEN NOT v_filters ? v_key;
        v_val := v_filters->v_key;
        IF jsonb_typeof(v_val) IS DISTINCT FROM 'array' THEN
            RAISE EXCEPTION 'filters.%가 배열이 아닙니다', v_key USING ERRCODE = '22023', DETAIL = c_invalid;
        END IF;
        IF jsonb_array_length(v_val) NOT BETWEEN 1 AND 100 THEN
            RAISE EXCEPTION 'filters.%의 길이가 1~100을 벗어났습니다', v_key USING ERRCODE = '22023', DETAIL = c_invalid;
        END IF;
        IF EXISTS (SELECT 1 FROM jsonb_array_elements(v_val) s WHERE jsonb_typeof(s) IS DISTINCT FROM 'string') THEN
            RAISE EXCEPTION 'filters.%에 문자열이 아닌 값이 있습니다', v_key USING ERRCODE = '22023', DETAIL = c_invalid;
        END IF;
        IF (SELECT count(*) FROM jsonb_array_elements_text(v_val)) IS DISTINCT FROM
           (SELECT count(DISTINCT x) FROM jsonb_array_elements_text(v_val) x)
            OR EXISTS (
                SELECT 1 FROM jsonb_array_elements_text(v_val) s
                WHERE CASE v_key
                          WHEN 'countries' THEN s !~ '^[A-Z]{2}$'
                          WHEN 'languages' THEN s !~ '^[a-z]{2}$'
                          ELSE char_length(s) NOT BETWEEN 1 AND 100
                      END
            )
        THEN
            RAISE EXCEPTION 'filters.%에 형식이 틀린 값이나 중복 원소가 있습니다', v_key
                USING ERRCODE = '22023', DETAIL = c_invalid;
        END IF;
        v_applied := v_applied || v_key;
    END LOOP;
    IF v_filters ? 'countries' THEN
        v_countries := ARRAY(SELECT jsonb_array_elements_text(v_filters->'countries'));
    END IF;
    IF v_filters ? 'languages' THEN
        v_languages := ARRAY(SELECT jsonb_array_elements_text(v_filters->'languages'));
    END IF;
    IF v_filters ? 'people' THEN
        -- 이름은 띄어쓰기를 없애고 소문자로 맞춘 뒤 정확히 같은지 본다(3.1절). 두 배열은 같은 순서다.
        SELECT array_agg(s ORDER BY ord), array_agg(lower(regexp_replace(s, '\s', '', 'g')) ORDER BY ord)
        INTO v_people_raw, v_people_norm
        FROM jsonb_array_elements_text(v_filters->'people') WITH ORDINALITY AS p(s, ord);
    END IF;

    -- 7) preference(3.2절): 네 키가 모두 필수다.
    IF EXISTS (
        SELECT 1 FROM jsonb_object_keys(v_pref) k
        WHERE k NOT IN ('genre_ids', 'release_date_ranges', 'genre_enabled', 'era_enabled')
    ) THEN
        RAISE EXCEPTION 'preference에 허용되지 않은 키가 있습니다' USING ERRCODE = '22023', DETAIL = c_invalid;
    END IF;
    v_pref_eras := v_pref->'release_date_ranges';
    IF jsonb_typeof(v_pref->'genre_ids') IS DISTINCT FROM 'array'
        OR jsonb_typeof(v_pref_eras) IS DISTINCT FROM 'array'
        OR jsonb_typeof(v_pref->'genre_enabled') IS DISTINCT FROM 'boolean'
        OR jsonb_typeof(v_pref->'era_enabled') IS DISTINCT FROM 'boolean'
    THEN
        RAISE EXCEPTION 'preference의 필드가 없거나 타입이 다릅니다' USING ERRCODE = '22023', DETAIL = c_invalid;
    END IF;
    IF jsonb_array_length(v_pref->'genre_ids') > 100 OR jsonb_array_length(v_pref_eras) > 100 THEN
        RAISE EXCEPTION 'preference의 배열 길이가 상한을 벗어났습니다' USING ERRCODE = '22023', DETAIL = c_invalid;
    END IF;
    IF EXISTS (SELECT 1 FROM jsonb_array_elements(v_pref->'genre_ids') g
               WHERE jsonb_typeof(g) IS DISTINCT FROM 'number') THEN
        RAISE EXCEPTION 'preference.genre_ids에 숫자가 아닌 값이 있습니다' USING ERRCODE = '22023', DETAIL = c_invalid;
    END IF;
    IF EXISTS (SELECT 1 FROM jsonb_array_elements_text(v_pref->'genre_ids') g WHERE g !~ '^[1-9][0-9]{0,8}$')
        OR (SELECT count(*) FROM jsonb_array_elements_text(v_pref->'genre_ids')) IS DISTINCT FROM
           (SELECT count(DISTINCT x) FROM jsonb_array_elements_text(v_pref->'genre_ids') x)
    THEN
        RAISE EXCEPTION 'preference.genre_ids에 1 이상의 정수가 아닌 값이나 중복 원소가 있습니다'
            USING ERRCODE = '22023', DETAIL = c_invalid;
    END IF;
    v_pref_genres := ARRAY(SELECT g::INTEGER FROM jsonb_array_elements_text(v_pref->'genre_ids') g);
    v_genre_on := (v_pref->>'genre_enabled')::BOOLEAN;
    v_era_on := (v_pref->>'era_enabled')::BOOLEAN;

    -- 8) 공개일 구간(release_date_ranges, preference.release_date_ranges): 형식과 실제 날짜, from <= to
    FOR v_era IN SELECT * FROM jsonb_array_elements(v_eras || v_pref_eras) LOOP
        IF jsonb_typeof(v_era) IS DISTINCT FROM 'object' THEN
            RAISE EXCEPTION 'release_date_ranges 원소가 object가 아닙니다' USING ERRCODE = '22023', DETAIL = c_invalid;
        END IF;
        IF EXISTS (SELECT 1 FROM jsonb_object_keys(v_era) k WHERE k NOT IN ('from', 'to')) THEN
            RAISE EXCEPTION 'release_date_ranges 원소에 허용되지 않은 키가 있습니다'
                USING ERRCODE = '22023', DETAIL = c_invalid;
        END IF;
        IF jsonb_typeof(v_era->'from') IS DISTINCT FROM 'string' OR jsonb_typeof(v_era->'to') IS DISTINCT FROM 'string' THEN
            RAISE EXCEPTION 'release_date_ranges의 from/to가 없거나 문자열이 아닙니다'
                USING ERRCODE = '22023', DETAIL = c_invalid;
        END IF;
        IF (v_era->>'from') !~ '^\d{4}-\d{2}-\d{2}$' OR (v_era->>'to') !~ '^\d{4}-\d{2}-\d{2}$' THEN
            RAISE EXCEPTION 'release_date_ranges 날짜 형식이 올바르지 않습니다' USING ERRCODE = '22023', DETAIL = c_invalid;
        END IF;
        BEGIN
            v_from_date := (v_era->>'from')::DATE;
            v_to_date := (v_era->>'to')::DATE;
        EXCEPTION WHEN data_exception THEN
            RAISE EXCEPTION 'release_date_ranges 날짜가 존재하지 않습니다' USING ERRCODE = '22023', DETAIL = c_invalid;
        END;
        IF v_from_date > v_to_date THEN
            RAISE EXCEPTION 'release_date_ranges의 from이 to보다 뒤입니다' USING ERRCODE = '22023', DETAIL = c_invalid;
        END IF;
    END LOOP;

    -- 9) 정책. v2의 식을 쓰는 활성 정책만 받는다. v1의 정책 이름을 넣으면 거절한다.
    SELECT semantic_weight, quality_weight, preference_weight, preference_genre_weight, preference_era_weight,
           is_active, cosine_transform
    INTO v_policy
    FROM rag.rerank_policies WHERE policy_version = v_policy_version;
    IF NOT FOUND OR NOT v_policy.is_active OR v_policy.cosine_transform IS DISTINCT FROM 'minmax_pool_v1' THEN
        RAISE EXCEPTION 'policy_version을 찾을 수 없거나 비활성이거나 v2의 정책이 아닙니다'
            USING ERRCODE = '22023', DETAIL = '{"domain_code":"POLICY_VERSION_UNAVAILABLE"}';
    END IF;
    v_w_sem := v_policy.semantic_weight;
    v_w_pop := v_policy.quality_weight;
    v_w_pref := v_policy.preference_weight;
    v_w_genre := v_policy.preference_genre_weight;
    v_w_era := v_policy.preference_era_weight;

    -- 10) filter_groups의 값 대조(v1·V17과 같은 규칙과 오류 코드)
    SELECT g_text INTO v_unknown_genre
    FROM jsonb_array_elements(v_groups) AS grp,
         LATERAL jsonb_array_elements_text((grp->'must_genre_ids') || (grp->'any_genre_ids')) AS g_text
    WHERE NOT EXISTS (SELECT 1 FROM catalog.genres WHERE genre_id = g_text::INTEGER)
    LIMIT 1;
    IF v_unknown_genre IS NOT NULL THEN
        RAISE EXCEPTION '알 수 없는 genre_id입니다'
            USING ERRCODE = '22023', DETAIL = '{"domain_code":"UNKNOWN_OR_INACTIVE_OPTION"}';
    END IF;

    FOR v_grp IN SELECT * FROM jsonb_array_elements(v_groups) LOOP
        IF NOT EXISTS (
            SELECT 1 FROM catalog.preference_options po
            WHERE po.option_id = (v_grp->>'group_option_id')::UUID AND po.kind = 'CONTENT_TYPE'
              AND po.is_active AND po.is_available
        ) THEN
            RAISE EXCEPTION 'group_option_id가 없거나 비활성/준비중이거나 CONTENT_TYPE이 아닙니다'
                USING ERRCODE = '22023', DETAIL = '{"domain_code":"UNKNOWN_OR_INACTIVE_OPTION"}';
        END IF;

        SELECT array_agg(DISTINCT sel::UUID) INTO v_selected_ids
        FROM jsonb_array_elements_text(v_grp->'selected_option_ids') sel;
        IF EXISTS (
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
        SELECT array_agg(DISTINCT g::INTEGER ORDER BY g::INTEGER) INTO v_given_genres
        FROM jsonb_array_elements_text(v_grp->'any_genre_ids') g;
        IF v_actual_genres IS DISTINCT FROM v_given_genres THEN
            RAISE EXCEPTION 'any_genre_ids가 selected_option_ids의 실제 장르 매핑과 다릅니다'
                USING ERRCODE = '22023', DETAIL = '{"domain_code":"MAPPING_VERSION_MISMATCH"}';
        END IF;
    END LOOP;

    -- 11) OTT: 선택한 제공처가 모두 비활성이면 오류다(v1과 같음)
    v_ott_ids := ARRAY(SELECT DISTINCT elem::UUID FROM jsonb_array_elements_text(v_ott_raw) AS elem);
    v_excluded_ids := ARRAY(SELECT DISTINCT elem::UUID FROM jsonb_array_elements_text(v_excluded_raw) AS elem);
    v_has_groups := jsonb_array_length(v_groups) > 0;
    v_has_eras := jsonb_array_length(v_eras) > 0;
    v_has_ott := cardinality(v_ott_ids) > 0;
    v_has_excluded := cardinality(v_excluded_ids) > 0;
    IF v_has_ott THEN
        SELECT count(*) INTO v_active_ott_count
        FROM catalog.ott_providers WHERE ott_provider_id = ANY (v_ott_ids) AND is_active;
        IF v_active_ott_count = 0 THEN
            RAISE EXCEPTION '선택한 OTT가 모두 비활성입니다'
                USING ERRCODE = '22023', DETAIL = '{"domain_code":"NO_ACTIVE_SELECTED_PROVIDER"}';
        END IF;
    END IF;

    -- applied_filters: 이번 호출에서 실제로 적용한 조건의 이름(5절). 이름순으로 돌려준다.
    IF v_has_groups THEN v_applied := v_applied || 'filter_groups'::TEXT; END IF;
    IF v_has_eras THEN v_applied := v_applied || 'release_date_ranges'::TEXT; END IF;
    IF v_has_ott THEN v_applied := v_applied || 'ott_provider_ids'::TEXT; END IF;
    IF v_has_excluded THEN v_applied := v_applied || 'excluded_content_ids'::TEXT; END IF;
    v_applied := ARRAY(SELECT x FROM unnest(v_applied) x ORDER BY x);

    -- 12) 검색. 한 문장이므로 모든 CTE가 같은 snapshot을 본다.
    WITH base AS MATERIALIZED (
        -- 검색 가능한 작품 전체. 인지도의 분모와 검색 전 조건이 이 집합에서 나온다.
        SELECT c.content_id, c.media_type, c.title, c.overview, c.original_language, c.vote_count, c.is_adult,
               c.initial_release_date,
               coalesce(extract(YEAR FROM c.initial_release_date)::INTEGER, c.release_year) AS year,
               m.runtime_minutes, m.collection_id,
               t.number_of_seasons AS seasons, t.number_of_episodes AS episodes,
               CASE c.media_type WHEN 'movie' THEN m.certification_kr_normalized
                                 ELSE t.certification_normalized END AS rating,
               g.genre_ids,
               -- TV 종류의 판정(3.1절). 위에서부터 보고 조건 중 하나라도 해당하면 그 종류다.
               -- variety를 먼저 보므로 variety와 other의 조건에 모두 해당하는 작품은 variety다.
               CASE
                   WHEN c.media_type <> 'tv' THEN NULL
                   WHEN coalesce(t.tv_type IN ('Reality', 'Talk Show'), false)
                        OR c.content_type = 'VARIETY'
                        OR g.genre_ids && ARRAY[10764, 10767] THEN 'variety'
                   WHEN coalesce(t.tv_type IN ('Documentary', 'News'), false)
                        OR c.content_type IN ('FACTUAL', 'ANIMATION')
                        OR g.genre_ids && ARRAY[99, 10763, 16] THEN 'other'
                   ELSE 'series'
               END AS tv_kind
        FROM catalog.contents c
        LEFT JOIN catalog.movie_details m ON m.content_id = c.content_id
        LEFT JOIN catalog.tv_series_details t ON t.content_id = c.content_id
        CROSS JOIN LATERAL (
            SELECT coalesce(array_agg(cg.genre_id ORDER BY cg.genre_id), '{}'::INTEGER[]) AS genre_ids
            FROM catalog.content_genres cg WHERE cg.content_id = c.content_id
        ) g
        WHERE c.is_searchable
    ),
    denom AS (
        -- 인지도의 분모(4절): 요청의 필터를 적용하기 전의, 매체별 검색 가능한 작품 전체의 최댓값.
        SELECT media_type, max(ln(1 + vote_count::DOUBLE PRECISION)) AS max_log
        FROM base GROUP BY media_type
    ),
    filtered AS MATERIALIZED (
        -- 검색 전 조건(3.1절). 모든 조건을 의미 검색 전에 적용한다. 값이 없는 작품은 그 값에 조건이
        -- 걸렸을 때만 빠진다.
        SELECT b.*, d.document_id, d.document_version, d.tags, d.situations,
               e.embedding_id, e.embedding_version,
               (1 - (e.embedding OPERATOR(catalog.<=>) p_query_embedding))::DOUBLE PRECISION AS sim,
               -- 취향(4절): 0.7 × 장르 일치 + 0.3 × 시대 일치. 꺼진 항목은 0이고 다시 나누지 않는다.
               v_w_genre * (v_genre_on AND b.genre_ids && v_pref_genres)::INTEGER
               + v_w_era * (v_era_on AND b.initial_release_date IS NOT NULL AND EXISTS (
                     SELECT 1 FROM jsonb_array_elements(v_pref_eras) era
                     WHERE b.initial_release_date BETWEEN (era->>'from')::DATE AND (era->>'to')::DATE
                 ))::INTEGER AS pref
        FROM base b
        JOIN rag.content_search_documents d ON d.content_id = b.content_id AND d.generation_status = 'completed'
        JOIN rag.content_embeddings e ON e.document_id = d.document_id AND e.is_active AND e.status = 'completed'
            AND e.embedding_model = v_profile->>'model'
            AND e.document_format = v_profile->>'document_format'
            AND e.task_type = v_profile->>'document_task'
        WHERE NOT b.is_adult
          -- content_key를 만들 수 있는 작품만: TMDB 번호가 있어야 한다(파일 머리의 설명 참고).
          AND EXISTS (SELECT 1 FROM catalog.content_external_ids x
                      WHERE x.content_id = b.content_id AND x.source = 'tmdb')
          AND (NOT v_has_excluded OR NOT (b.content_id = ANY (v_excluded_ids)))
          AND (v_media IS NULL
               OR (v_media IN ('movie', 'tv') AND b.media_type = v_media)
               OR (v_media IN ('series', 'variety') AND b.media_type = 'tv' AND b.tv_kind = v_media))
          AND (v_g_any IS NULL OR b.genre_ids && v_g_any)
          AND (v_g_all IS NULL OR b.genre_ids @> v_g_all)
          AND (v_g_none IS NULL OR NOT (b.genre_ids && v_g_none))
          AND (v_rt_min IS NULL OR (b.runtime_minutes IS NOT NULL AND b.runtime_minutes >= v_rt_min))
          AND (v_rt_max IS NULL OR (b.runtime_minutes IS NOT NULL AND b.runtime_minutes <= v_rt_max))
          AND (v_rating_max_rank IS NULL
               OR (b.rating IS NOT NULL
                   AND array_position(ARRAY['ALL', '12', '15', '19'], b.rating) <= v_rating_max_rank))
          AND (NOT v_kids OR (b.rating IS NOT NULL AND b.rating = 'ALL'))
          AND (v_countries IS NULL OR EXISTS (
                  SELECT 1 FROM catalog.content_countries cc
                  WHERE cc.content_id = b.content_id AND cc.country_code = ANY (v_countries)))
          AND (v_languages IS NULL
               OR (b.original_language IS NOT NULL AND b.original_language = ANY (v_languages)))
          AND (v_year_min IS NULL OR (b.initial_release_date IS NOT NULL
                                      AND extract(YEAR FROM b.initial_release_date) >= v_year_min))
          AND (v_year_max IS NULL OR (b.initial_release_date IS NOT NULL
                                      AND extract(YEAR FROM b.initial_release_date) <= v_year_max))
          AND (v_seasons_min IS NULL OR (b.seasons IS NOT NULL AND b.seasons >= v_seasons_min))
          AND (v_seasons_max IS NULL OR (b.seasons IS NOT NULL AND b.seasons <= v_seasons_max))
          AND (v_episodes_min IS NULL OR (b.episodes IS NOT NULL AND b.episodes >= v_episodes_min))
          AND (v_episodes_max IS NULL OR (b.episodes IS NOT NULL AND b.episodes <= v_episodes_max))
          -- 인물: 출연자와 감독의 표시 이름·원어 이름 가운데 하나라도 같으면 통과한다.
          AND (v_people_norm IS NULL OR EXISTS (
                  SELECT 1 FROM catalog.content_credits cr
                  JOIN catalog.people pe ON pe.person_id = cr.person_id
                  WHERE cr.content_id = b.content_id AND cr.role IN ('cast', 'director')
                    AND (lower(regexp_replace(pe.name, '\s', '', 'g')) = ANY (v_people_norm)
                         OR lower(regexp_replace(pe.original_name, '\s', '', 'g')) = ANY (v_people_norm))))
          -- 아래 세 조건은 v1과 같다.
          AND (NOT v_has_groups OR EXISTS (
                  SELECT 1 FROM jsonb_array_elements(v_groups) AS grp
                  WHERE EXISTS (SELECT 1 FROM jsonb_array_elements_text(grp->'media_types') mt WHERE mt = b.media_type)
                    AND b.genre_ids @> ARRAY(SELECT x::INTEGER FROM jsonb_array_elements_text(grp->'must_genre_ids') x)
                    AND b.genre_ids && ARRAY(SELECT x::INTEGER FROM jsonb_array_elements_text(grp->'any_genre_ids') x)))
          AND (NOT v_has_eras OR (b.initial_release_date IS NOT NULL AND EXISTS (
                  SELECT 1 FROM jsonb_array_elements(v_eras) AS era
                  WHERE b.initial_release_date BETWEEN (era->>'from')::DATE AND (era->>'to')::DATE)))
          AND (NOT v_has_ott OR EXISTS (
                  SELECT 1 FROM catalog.content_ott_availability a
                  JOIN catalog.ott_providers p ON p.ott_provider_id = a.ott_provider_id
                  WHERE a.content_id = b.content_id AND a.is_available AND p.is_active
                    AND a.ott_provider_id = ANY (v_ott_ids) AND a.region = v_region AND a.offer_type = v_offer_type))
    ),
    -- 관련도 후보(4절): 의미 검색 상위 100편 → 100편 안에서 점수 → 같은 collection은 한 편 → relevance_limit편.
    -- 동점은 모든 경계에서 vote_count가 많은 쪽, 그래도 같으면 content_id가 작은 쪽이다.
    pool AS (
        SELECT content_id, media_type, collection_id, vote_count, sim, pref
        FROM filtered ORDER BY sim DESC, vote_count DESC, content_id ASC LIMIT 100
    ),
    pool_stats AS (SELECT min(sim) AS mn, max(sim) AS mx FROM pool),
    pool_scored AS (
        SELECT p.content_id, p.collection_id, p.vote_count, p.pref,
               (p.sim - s.mn) / greatest(s.mx - s.mn, 1e-12::DOUBLE PRECISION) AS n_sem,
               ln(1 + p.vote_count::DOUBLE PRECISION) / greatest(dn.max_log, 1e-9::DOUBLE PRECISION) AS n_pop
        FROM pool p CROSS JOIN pool_stats s JOIN denom dn ON dn.media_type = p.media_type
    ),
    rel_ranked AS (
        SELECT *, v_w_sem * n_sem + v_w_pop * n_pop + v_w_pref * pref AS score FROM pool_scored
    ),
    rel_dedup AS (
        SELECT *, row_number() OVER (PARTITION BY collection_id
                                     ORDER BY score DESC, vote_count DESC, content_id ASC) AS rn
        FROM rel_ranked
    ),
    relevance AS (
        SELECT content_id, vote_count, n_sem, n_pop, pref, score
        FROM rel_dedup WHERE collection_id IS NULL OR rn = 1
        ORDER BY score DESC, vote_count DESC, content_id ASC LIMIT v_relevance_limit
    ),
    -- 유명작 후보(4절): 유명작 기준을 넘는 작품 중 의미 유사도 상위 famous_limit × 3편 → 같은 collection은
    -- 한 편 → 남은 작품 안에서 정규화 → 정규화 의미 + 0.20 × 취향 → 관련도와 겹치는 작품 제외 → famous_limit편.
    -- 인지도 항은 없다. famous_limit이 0이면 LIMIT 0이라 아무것도 뽑지 않는다.
    fam_pool AS (
        SELECT content_id, collection_id, vote_count, sim, pref
        FROM filtered
        WHERE vote_count >= CASE
                  WHEN media_type = 'movie' THEN CASE WHEN original_language = 'ko' THEN 100 ELSE 1000 END
                  ELSE CASE WHEN original_language = 'ko' THEN 20 ELSE 200 END
              END
        ORDER BY sim DESC, vote_count DESC, content_id ASC LIMIT v_famous_limit * 3
    ),
    fam_dedup AS (
        SELECT *, row_number() OVER (PARTITION BY collection_id
                                     ORDER BY sim DESC, vote_count DESC, content_id ASC) AS rn
        FROM fam_pool
    ),
    fam_kept AS (SELECT * FROM fam_dedup WHERE collection_id IS NULL OR rn = 1),
    fam_stats AS (SELECT min(sim) AS mn, max(sim) AS mx FROM fam_kept),
    fam_scored AS (
        SELECT k.content_id, k.vote_count, k.pref,
               (k.sim - s.mn) / greatest(s.mx - s.mn, 1e-12::DOUBLE PRECISION) AS n_sem
        FROM fam_kept k CROSS JOIN fam_stats s
    ),
    famous AS (
        SELECT content_id, vote_count, n_sem, pref, n_sem + v_w_pref * pref AS score
        FROM fam_scored f
        WHERE NOT EXISTS (SELECT 1 FROM relevance r WHERE r.content_id = f.content_id)
        ORDER BY score DESC, vote_count DESC, content_id ASC LIMIT v_famous_limit
    ),
    chosen AS (
        SELECT 'relevance'::TEXT AS slot, content_id, n_sem, n_pop, pref, score FROM relevance
        UNION ALL
        SELECT 'famous'::TEXT, content_id, n_sem, NULL::DOUBLE PRECISION, pref, score FROM famous
    ),
    detailed AS (
        SELECT ch.slot, ch.score, f.vote_count, f.content_id,
               jsonb_build_object(
                   'content_id', f.content_id::TEXT,
                   'content_key', (
                       SELECT x.media_type || ':' || x.external_id::TEXT
                       FROM catalog.content_external_ids x
                       WHERE x.content_id = f.content_id AND x.source = 'tmdb'),
                   'slot', ch.slot,
                   'media_type', f.media_type,
                   'tv_kind', f.tv_kind,
                   'title', f.title,
                   'year', f.year,
                   'genres', to_jsonb(ARRAY(
                       SELECT gn.name FROM catalog.genres gn
                       WHERE gn.genre_id = ANY (f.genre_ids) ORDER BY gn.genre_id)),
                   'overview', f.overview,
                   'tags', to_jsonb(f.tags),
                   'situations', to_jsonb(f.situations),
                   'runtime_minutes', f.runtime_minutes,
                   'seasons', f.seasons,
                   'episodes', f.episodes,
                   'rating', f.rating,
                   'otts', to_jsonb(ARRAY(
                       SELECT p.name FROM catalog.content_ott_availability a
                       JOIN catalog.ott_providers p ON p.ott_provider_id = a.ott_provider_id
                       WHERE a.content_id = f.content_id AND a.is_available AND p.is_active
                         AND a.region = v_region AND a.offer_type = v_offer_type
                       ORDER BY p.name, p.ott_provider_id)),
                   'cast', to_jsonb(ARRAY(
                       SELECT coalesce(pe.name, pe.original_name) FROM catalog.content_credits cr
                       JOIN catalog.people pe ON pe.person_id = cr.person_id
                       WHERE cr.content_id = f.content_id AND cr.role = 'cast'
                       ORDER BY cr.billing_order, cr.person_id)),
                   'crew', (
                       SELECT coalesce(pe.name, pe.original_name) FROM catalog.content_credits cr
                       JOIN catalog.people pe ON pe.person_id = cr.person_id
                       WHERE cr.content_id = f.content_id
                         AND cr.role = CASE f.media_type WHEN 'movie' THEN 'director' ELSE 'creator' END
                       ORDER BY cr.person_id LIMIT 1),
                   'collection_id', f.collection_id,
                   'original_language', f.original_language,
                   'vote_count', f.vote_count,
                   'score', ch.score,
                   -- score_parts는 가중치를 곱하기 전의 값이다. 유명작의 popularity는 항상 null이다(5절).
                   'score_parts', jsonb_build_object('semantic', ch.n_sem, 'popularity', ch.n_pop, 'preference', ch.pref),
                   -- filter_evidence: 적용한 조건마다 이 작품의 실제 값(5절). 키는 applied_filters와 같다.
                   'filter_evidence', (
                       SELECT coalesce(jsonb_object_agg(ev.key, ev.value), '{}'::jsonb)
                       FROM jsonb_each(jsonb_build_object(
                           'media', CASE WHEN v_media IN ('series', 'variety') THEN f.tv_kind ELSE f.media_type END,
                           'genres_any', to_jsonb(ARRAY(
                               SELECT x FROM unnest(f.genre_ids) x WHERE x = ANY (v_g_any) ORDER BY x)),
                           'genres_all', to_jsonb(ARRAY(
                               SELECT x FROM unnest(f.genre_ids) x WHERE x = ANY (v_g_all) ORDER BY x)),
                           'genres_none', to_jsonb(ARRAY(
                               SELECT x FROM unnest(f.genre_ids) x WHERE x = ANY (v_g_none) ORDER BY x)),
                           'runtime_min', f.runtime_minutes,
                           'runtime_max', f.runtime_minutes,
                           'rating_max', f.rating,
                           'kids_safe', f.rating,
                           'countries', to_jsonb(ARRAY(
                               SELECT cc.country_code FROM catalog.content_countries cc
                               WHERE cc.content_id = f.content_id AND cc.country_code = ANY (v_countries)
                               ORDER BY cc.country_code)),
                           'languages', to_jsonb(ARRAY(
                               SELECT l FROM unnest(v_languages) l WHERE l = f.original_language ORDER BY l)),
                           'people', to_jsonb(ARRAY(
                               SELECT pp.raw FROM unnest(v_people_raw, v_people_norm) WITH ORDINALITY AS pp(raw, norm, ord)
                               WHERE EXISTS (
                                   SELECT 1 FROM catalog.content_credits cr
                                   JOIN catalog.people pe ON pe.person_id = cr.person_id
                                   WHERE cr.content_id = f.content_id AND cr.role IN ('cast', 'director')
                                     AND (lower(regexp_replace(pe.name, '\s', '', 'g')) = pp.norm
                                          OR lower(regexp_replace(pe.original_name, '\s', '', 'g')) = pp.norm))
                               ORDER BY pp.ord)),
                           'release_year_min', extract(YEAR FROM f.initial_release_date)::INTEGER,
                           'release_year_max', extract(YEAR FROM f.initial_release_date)::INTEGER,
                           'seasons_min', f.seasons,
                           'seasons_max', f.seasons,
                           'episodes_min', f.episodes,
                           'episodes_max', f.episodes,
                           'ott_provider_ids', to_jsonb(ARRAY(
                               SELECT a.ott_provider_id::TEXT FROM catalog.content_ott_availability a
                               JOIN catalog.ott_providers p ON p.ott_provider_id = a.ott_provider_id
                               WHERE a.content_id = f.content_id AND a.is_available AND p.is_active
                                 AND a.ott_provider_id = ANY (v_ott_ids)
                                 AND a.region = v_region AND a.offer_type = v_offer_type
                               ORDER BY a.ott_provider_id::TEXT)),
                           'excluded_content_ids', f.content_id = ANY (v_excluded_ids),
                           'filter_groups', to_jsonb(ARRAY(
                               SELECT grp->>'group_option_id'
                               FROM jsonb_array_elements(v_groups) WITH ORDINALITY AS gg(grp, ord)
                               WHERE EXISTS (SELECT 1 FROM jsonb_array_elements_text(grp->'media_types') mt
                                             WHERE mt = f.media_type)
                                 AND f.genre_ids @> ARRAY(
                                         SELECT x::INTEGER FROM jsonb_array_elements_text(grp->'must_genre_ids') x)
                                 AND f.genre_ids && ARRAY(
                                         SELECT x::INTEGER FROM jsonb_array_elements_text(grp->'any_genre_ids') x)
                               ORDER BY gg.ord)),
                           'release_date_ranges', f.initial_release_date::TEXT
                       )) ev
                       WHERE ev.key = ANY (v_applied)),
                   'document_id', f.document_id::TEXT,
                   'document_version', f.document_version,
                   'embedding_id', f.embedding_id::TEXT,
                   'embedding_version', f.embedding_version
               ) AS item
        FROM chosen ch JOIN filtered f ON f.content_id = ch.content_id
    )
    SELECT jsonb_build_object(
        'contract_version', 'rag-search-v2',
        'status', 'OK',
        'relevance', coalesce(
            (SELECT jsonb_agg(item ORDER BY score DESC, vote_count DESC, content_id ASC)
             FROM detailed WHERE slot = 'relevance'), '[]'::jsonb),
        'famous', coalesce(
            (SELECT jsonb_agg(item ORDER BY score DESC, vote_count DESC, content_id ASC)
             FROM detailed WHERE slot = 'famous'), '[]'::jsonb),
        'metadata', jsonb_build_object(
            'result_count', jsonb_build_object(
                'relevance', (SELECT count(*) FROM relevance),
                'famous', (SELECT count(*) FROM famous)),
            'semantic_pool_size', (SELECT count(*) FROM pool),
            'mapping_version', v_mapping_version,
            'policy_version', v_policy_version,
            'embedding_profile', v_profile,
            'capabilities', jsonb_build_object(
                'filters', to_jsonb(c_capabilities),
                'applied_filters', to_jsonb(v_applied))
        )
    ) INTO v_result;

    RETURN v_result;
END $$;

-- 4) 권한과 소유권 ------------------------------------------------------------------------
-- V14와 같은 순서다. 함수가 아직 migration 계정 소유일 때 PUBLIC EXECUTE를 회수하고 호출자 역할에
-- EXECUTE를 준 뒤, 소유권을 전용 소유자 역할로 옮긴다. 이전에 필요한 스키마 CREATE와 SET 멤버십은
-- 이 블록 안에서만 주고 바로 회수한다. 그래야 CREATEROLE만 있는 계정에서도 끝까지 동작한다.

REVOKE ALL ON FUNCTION rag.search_contents_v2(catalog.vector, jsonb) FROM PUBLIC;

DO $$
DECLARE
    definer_owner TEXT := current_database() || '_rag_search_definer';
    caller TEXT := current_database() || '_recommend_search';
BEGIN
    EXECUTE format('GRANT EXECUTE ON FUNCTION rag.search_contents_v2(catalog.vector, jsonb) TO %I', caller);

    EXECUTE format('GRANT CREATE ON SCHEMA rag TO %I', definer_owner);
    EXECUTE format('GRANT %I TO %I WITH INHERIT FALSE, SET TRUE', definer_owner, current_user);
    EXECUTE format('ALTER FUNCTION rag.search_contents_v2(catalog.vector, jsonb) OWNER TO %I', definer_owner);
    EXECUTE format('REVOKE %I FROM %I', definer_owner, current_user);
    EXECUTE format('REVOKE CREATE ON SCHEMA rag FROM %I', definer_owner);
END $$;
