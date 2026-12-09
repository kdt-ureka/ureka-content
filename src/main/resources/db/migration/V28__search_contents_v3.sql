-- 검색 함수 v3: 클릭 취향과 선호 국가로 취향 가산점을 매기고, 뺄 나라·원어를 거른다 (ureka-content 이슈 #67)
--
-- 기준 문서: ureka-docs db/erd-v1.1/18_검색함수_v3_인터페이스_정의서.md (이하 "정의서")
--
-- 이 파일이 하는 일
--   1) 재정렬 정책 표에 v3의 식(cosine_transform = 'minmax_pool_v3')과 그 식이 쓰는 열을 더하고,
--      rag-rerank-v3 행을 넣는다 (정의서 4.4절).
--   2) 기준 비율 표 rag.preference_base_rates와, 이 표를 다시 세는 함수 rag.refresh_preference_base_rates()를
--      만들고 한 번 부른다 (정의서 4.4절). 다시 세는 함수는 정의서에 없고 구현에서 더했다. 마이그레이션
--      때 작품이 없는 DB(ureka-local은 Flyway 뒤에 seed를 넣고, 시험은 시험마다 작품을 넣는다)에서도
--      작품을 넣은 뒤 이 함수를 부르면 v3을 쓸 수 있다.
--   3) 장르 묶음 규칙을 함수 rag.preference_genre_key()에 둔다. 기준 비율을 셀 때와 검색할 때 같은
--      규칙을 쓰기 위해서다 (정의서 4.2절).
--   4) 검색 함수 rag.search_contents_v3을 만든다. 본문은 V26의 v2에서 시작했고, 달라진 곳에는 "v3" 주석을 달았다.
--      복사해 온 주석의 절 번호는 v2 정의서(17_검색함수_v2_인터페이스_정의서.md)의 번호이고, "v3" 주석의 절
--      번호는 v3 정의서의 번호다.
--   5) 권한과 소유권을 V19와 같은 순서로 정한다.
--
-- 그대로인 것: v1·v2 함수, rag-rerank-v1·v2 정책 행의 값과 뜻, "식마다 활성 정책은 하나"라는 규칙.

-- 1) 재정렬 정책 --------------------------------------------------------------------------
-- v3의 취향 항은 v2의 열(preference_weight, preference_genre_weight)을 그대로 쓰고, 시대 비율 대신 국가 비율과
-- 클릭 점수의 값을 새 열로 둔다. 새 열은 v3의 식에서만 쓰고 v1·v2 행에서는 NULL이다.

ALTER TABLE rag.rerank_policies
    ADD COLUMN preference_country_weight NUMERIC(5,4),
    ADD COLUMN click_boost_cap NUMERIC(6,4),
    ADD COLUMN click_min_count INTEGER,
    ADD COLUMN click_share_basis NUMERIC(5,4),
    ADD COLUMN click_trust_cap NUMERIC(5,4),
    ADD COLUMN click_trust_basis INTEGER,
    DROP CONSTRAINT rerank_policies_cosine_transform_check,
    ADD CONSTRAINT rerank_policies_cosine_transform_check
        CHECK (cosine_transform IN ('shift_scale_v1', 'minmax_pool_v1', 'minmax_pool_v3')),
    DROP CONSTRAINT rerank_policies_formula_columns_check,
    ADD CONSTRAINT rerank_policies_formula_columns_check CHECK (
        (cosine_transform = 'shift_scale_v1'
            AND vote_count_cap IS NOT NULL
            AND preference_weight IS NULL AND preference_genre_weight IS NULL AND preference_era_weight IS NULL
            AND preference_country_weight IS NULL AND click_boost_cap IS NULL AND click_min_count IS NULL
            AND click_share_basis IS NULL AND click_trust_cap IS NULL AND click_trust_basis IS NULL)
        OR
        (cosine_transform = 'minmax_pool_v1'
            AND vote_count_cap IS NULL
            AND preference_weight IS NOT NULL AND preference_weight BETWEEN 0 AND 1
            AND preference_genre_weight IS NOT NULL AND preference_genre_weight BETWEEN 0 AND 1
            AND preference_era_weight IS NOT NULL AND preference_era_weight BETWEEN 0 AND 1
            AND preference_country_weight IS NULL AND click_boost_cap IS NULL AND click_min_count IS NULL
            AND click_share_basis IS NULL AND click_trust_cap IS NULL AND click_trust_basis IS NULL)
        OR
        -- 상한 배율은 1보다 커야 한다. 점수 식이 (배율 − 1) ÷ (상한 배율 − 1)이기 때문이다.
        -- 비중 기준은 0보다 커야 한다. 점수 식이 클릭 비율 ÷ 비중 기준이기 때문이다.
        (cosine_transform = 'minmax_pool_v3'
            AND vote_count_cap IS NULL
            AND preference_weight IS NOT NULL AND preference_weight BETWEEN 0 AND 1
            AND preference_genre_weight IS NOT NULL AND preference_genre_weight BETWEEN 0 AND 1
            AND preference_era_weight IS NULL
            AND preference_country_weight IS NOT NULL AND preference_country_weight BETWEEN 0 AND 1
            AND click_boost_cap IS NOT NULL AND click_boost_cap > 1
            AND click_min_count IS NOT NULL AND click_min_count >= 1
            AND click_share_basis IS NOT NULL AND click_share_basis > 0 AND click_share_basis <= 1
            AND click_trust_cap IS NOT NULL AND click_trust_cap BETWEEN 0 AND 1
            AND click_trust_basis IS NOT NULL AND click_trust_basis >= 1)
    );

COMMENT ON COLUMN rag.rerank_policies.cosine_transform IS
    'shift_scale_v1: v1의 식(1 - distance / 2). minmax_pool_v1: v2의 식(후보 풀 안에서 최솟값·최댓값 정규화). '
    'minmax_pool_v3: v3의 식(정규화는 v2와 같고, 취향 항에 클릭 취향과 국가를 넣음)';
COMMENT ON COLUMN rag.rerank_policies.preference_weight IS 'minmax_pool_v1·v3에서 쓴다. 취향 항의 가중치';
COMMENT ON COLUMN rag.rerank_policies.preference_genre_weight IS 'minmax_pool_v1·v3에서 쓴다. 취향 안에서 장르 항의 비율';
COMMENT ON COLUMN rag.rerank_policies.preference_era_weight IS 'minmax_pool_v1에서만 쓴다. 취향 안에서 시대 일치의 비율. v3에서는 NULL';
COMMENT ON COLUMN rag.rerank_policies.preference_country_weight IS 'minmax_pool_v3에서만 쓴다. 취향 안에서 국가 항의 비율';
COMMENT ON COLUMN rag.rerank_policies.click_boost_cap IS 'minmax_pool_v3에서만 쓴다. 클릭 점수의 상한 배율(1보다 큼)';
COMMENT ON COLUMN rag.rerank_policies.click_min_count IS 'minmax_pool_v3에서만 쓴다. 클릭 점수를 주는 최소 편수';
COMMENT ON COLUMN rag.rerank_policies.click_share_basis IS 'minmax_pool_v3에서만 쓴다. 클릭 점수의 비중 기준';
COMMENT ON COLUMN rag.rerank_policies.click_trust_cap IS 'minmax_pool_v3에서만 쓴다. 온보딩 값이 있을 때 클릭 신뢰도의 상한';
COMMENT ON COLUMN rag.rerank_policies.click_trust_basis IS 'minmax_pool_v3에서만 쓴다. 신뢰도가 1이 되는 누른 작품 수';

-- 출발값은 정의서 4.4절의 표다. 같은 이름의 행이 이미 있으면 조용히 건너뛰지 않고 실패한다(V19와 같은 이유).
INSERT INTO rag.rerank_policies
    (policy_version, cosine_transform, semantic_weight, quality_weight, vote_count_cap,
     preference_weight, preference_genre_weight, preference_era_weight, preference_country_weight,
     click_boost_cap, click_min_count, click_share_basis, click_trust_cap, click_trust_basis,
     is_active, description)
VALUES ('rag-rerank-v3', 'minmax_pool_v3', 0.8500, 0.1500, NULL,
        0.2000, 0.7000, NULL, 0.3000,
        3.0000, 2, 0.3000, 0.5000, 5,
        true, '검색 함수 v3의 정책(ureka-docs 18 정의서 4.4절). 측정 없이 정한 출발값. 변경 시 새 버전 발급');

-- 2) 장르 묶음 규칙 ----------------------------------------------------------------------
-- 정의서 4.2절: TMDB가 영화와 TV에 번호를 따로 매긴 세 장르는 하나로 센다. 묶은 장르의 키는 묶음에 든 번호
-- 가운데 가장 작은 번호다. 액션 = 28 + 10759, SF·판타지 = 14 + 878 + 10765, 전쟁 = 10752 + 10768.
-- 온보딩 장르 일치(4.1절)에는 쓰지 않는다.

CREATE FUNCTION rag.preference_genre_key(p_genre_id INTEGER) RETURNS INTEGER
    LANGUAGE sql IMMUTABLE STRICT PARALLEL SAFE AS $$
    SELECT CASE p_genre_id
               WHEN 10759 THEN 28
               WHEN 878 THEN 14
               WHEN 10765 THEN 14
               WHEN 10768 THEN 10752
               ELSE p_genre_id
           END
$$;
COMMENT ON FUNCTION rag.preference_genre_key(INTEGER) IS
    '클릭 취향의 장르 키(ureka-docs 18 정의서 4.2절). 기준 비율을 셀 때와 검색 함수 v3이 같은 규칙을 쓴다';

-- 3) 기준 비율 ---------------------------------------------------------------------------
-- 정의서 4.4절. 장르(4.2절의 장르 키)와 국가마다, 검색 가능한 작품 가운데 그 값이 붙은 작품의 수를 저장한다.
-- 기준 비율은 content_count ÷ total_count다. 작품이 0편인 값은 행을 두지 않는다.

CREATE TABLE rag.preference_base_rates (
    dimension TEXT NOT NULL,
    key TEXT NOT NULL,
    content_count INTEGER NOT NULL,
    total_count INTEGER NOT NULL,
    counted_at TIMESTAMPTZ NOT NULL,
    PRIMARY KEY (dimension, key),
    CHECK (dimension IN ('genre', 'country')),
    CHECK (char_length(key) > 0),
    CHECK (content_count >= 1 AND content_count <= total_count)
);
COMMENT ON TABLE rag.preference_base_rates IS
    '클릭 취향의 기준 비율(ureka-docs 18 정의서 4.4절). rag.refresh_preference_base_rates()로 다시 센다. 검색 함수 v3만 읽는다';
COMMENT ON COLUMN rag.preference_base_rates.dimension IS 'genre 또는 country';
COMMENT ON COLUMN rag.preference_base_rates.key IS '장르는 rag.preference_genre_key()의 값(번호를 문자로), 국가는 국가 코드';
COMMENT ON COLUMN rag.preference_base_rates.content_count IS '그 장르(국가)가 붙은 검색 가능한 작품 수';
COMMENT ON COLUMN rag.preference_base_rates.total_count IS '검색 가능한 작품 전체 수';
COMMENT ON COLUMN rag.preference_base_rates.counted_at IS '센 시각';

-- 다시 세는 함수. 표를 비우고 한 트랜잭션 안에서 다시 채우므로, 검색 함수는 이전 값이나 새 값 가운데 하나만
-- 본다. 두 곳에서 동시에 부르면 뒤에 부른 쪽이 앞의 트랜잭션이 끝날 때까지 기다린다(표 잠금).
-- 부르는 곳: 이 마이그레이션, 작품을 넣은 뒤의 ureka-local seed와 content 시험. 지식베이스 데이터(작품,
-- 장르, 국가, 검색 가능 표시)를 고치는 마이그레이션이나 적재도 같은 작업 안에서 부른다(정의서 4.4절).
-- 실행 권한은 표의 소유자(이 마이그레이션을 실행한 계정)만 가진다. 적재 계정에 줄지는 적재 연동 때 정한다.
-- 호출자 권한으로 실행하고(SECURITY INVOKER), 소유자는 이 마이그레이션을 실행한 계정 그대로 둔다.
-- 검색 함수의 소유 역할(definer)에 넘기지 않는다. 그 역할은 이 표를 읽기만 해야 하기 때문이다.

CREATE FUNCTION rag.refresh_preference_base_rates() RETURNS void
    LANGUAGE plpgsql SECURITY INVOKER SET search_path = pg_catalog, pg_temp AS $$
DECLARE
    v_total INTEGER;
    v_now TIMESTAMPTZ := now();
BEGIN
    LOCK TABLE rag.preference_base_rates IN SHARE ROW EXCLUSIVE MODE;
    DELETE FROM rag.preference_base_rates;

    SELECT count(*) INTO v_total FROM catalog.contents WHERE is_searchable;
    IF v_total = 0 THEN
        RETURN;
    END IF;

    -- 한 작품에 같은 묶음의 번호가 두 개 붙어 있어도(예: 14와 878) 한 번만 센다.
    INSERT INTO rag.preference_base_rates (dimension, key, content_count, total_count, counted_at)
    SELECT 'genre', k.genre_key::TEXT, count(DISTINCT k.content_id), v_total, v_now
    FROM (
        SELECT cg.content_id, rag.preference_genre_key(cg.genre_id) AS genre_key
        FROM catalog.content_genres cg
        JOIN catalog.contents c ON c.content_id = cg.content_id
        WHERE c.is_searchable
    ) k
    GROUP BY k.genre_key;

    INSERT INTO rag.preference_base_rates (dimension, key, content_count, total_count, counted_at)
    SELECT 'country', cc.country_code, count(DISTINCT cc.content_id), v_total, v_now
    FROM catalog.content_countries cc
    JOIN catalog.contents c ON c.content_id = cc.content_id
    WHERE c.is_searchable
    GROUP BY cc.country_code;
END $$;
COMMENT ON FUNCTION rag.refresh_preference_base_rates() IS
    '기준 비율 표를 검색 가능한 작품으로 다시 센다(ureka-docs 18 정의서 4.4절). 작품을 넣거나 고친 작업 안에서 부른다';

SELECT rag.refresh_preference_base_rates();

-- 4) 검색 함수 ---------------------------------------------------------------------------
-- 이 함수는 migration을 실행하는 계정 소유로 만들어지고, 소유권은 맨 끝에서 옮긴다(V19와 같은 순서).

CREATE FUNCTION rag.search_contents_v3(
    p_query_embedding catalog.vector(1024),
    p_spec jsonb
) RETURNS jsonb
    LANGUAGE plpgsql SECURITY DEFINER SET search_path = pg_catalog, pg_temp AS $$
DECLARE
    c_invalid          CONSTANT TEXT := '{"domain_code":"INVALID_SEARCH_INPUT"}';
    c_uuid             CONSTANT TEXT := '^[0-9a-f]{8}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{12}$';
    -- v2 정의서 3.1절의 조건 17개 + v3의 2개(countries_none 3.3절, languages_none 3.4절).
    -- 이 목록에 없는 filters의 키는 UNSUPPORTED_FILTER다.
    c_filter_keys      CONSTANT TEXT[] := ARRAY[
        'media', 'genres_any', 'genres_all', 'genres_none', 'runtime_min', 'runtime_max', 'kids_safe',
        'rating_max', 'countries', 'languages', 'release_year_min', 'release_year_max', 'seasons_min',
        'seasons_max', 'episodes_min', 'episodes_max', 'people',
        'countries_none', 'languages_none'];   -- v3
    -- metadata.capabilities.filters: 이 함수가 지원하는 조건의 이름(위 19개 + v1에서 온 4개 + V21의 2개).
    -- 순서는 바이트 순서(COLLATE "C")다. v3: countries_none, languages_none을 더했다.
    c_capabilities     CONSTANT TEXT[] := ARRAY[
        'countries', 'countries_none', 'episodes_max', 'episodes_min', 'exclude_titles', 'excluded_content_ids',
        'filter_groups', 'genres_all', 'genres_any', 'genres_none', 'kids_safe', 'languages', 'languages_none',
        'media', 'ott_provider_ids', 'people', 'rating_max', 'reference_titles', 'release_date_ranges',
        'release_year_max', 'release_year_min', 'runtime_max', 'runtime_min', 'seasons_max', 'seasons_min'];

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
    -- v3: 클릭 요약(3.1절). JSON은 검사 단계에서 배열로 바꿔 둔다. 검색 문장이 작품마다 JSON을 풀지 않게
    -- 하기 위해서다.
    v_clicks           JSONB;
    v_ignored_raw      JSONB;
    v_click_ids        UUID[];
    v_click_weights    INTEGER[];
    v_ignored_ids      UUID[];
    -- V21(3.5절): 기준 작품과 제목 제외. raw는 요청의 제목 그대로, norm은 대조용으로 맞춘 값이고 두 배열은
    -- 같은 순서다.
    v_has_ref          BOOLEAN;
    v_has_ex           BOOLEAN;
    v_ref_weight       DOUBLE PRECISION;
    v_ref_raw          TEXT[];
    v_ref_norm         TEXT[];
    v_ex_raw           TEXT[];
    v_ex_norm          TEXT[];
    v_title_norms      TEXT[];
    v_degenerate       BOOLEAN;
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
    v_countries_none   TEXT[];   -- v3(3.3절)
    v_languages_none   TEXT[];   -- v3(3.4절)
    v_people_raw       TEXT[];
    v_people_norm      TEXT[];
    v_ott_ids          UUID[];
    v_excluded_ids     UUID[];
    v_has_groups       BOOLEAN;
    v_has_eras         BOOLEAN;
    v_has_ott          BOOLEAN;
    v_has_excluded     BOOLEAN;
    v_pref_genres      INTEGER[];
    v_pref_countries   TEXT[];   -- v3
    v_genre_on         BOOLEAN;
    v_country_on       BOOLEAN;  -- v3: era_enabled 대신
    v_applied          TEXT[] := '{}';

    -- 정책의 가중치
    v_w_sem            DOUBLE PRECISION;
    v_w_pop            DOUBLE PRECISION;
    v_w_pref           DOUBLE PRECISION;
    v_w_genre          DOUBLE PRECISION;
    v_w_country        DOUBLE PRECISION;   -- v3
    v_boost_cap        DOUBLE PRECISION;   -- v3: 상한 배율
    v_min_count        INTEGER;            -- v3: 최소 편수
    v_share_basis      DOUBLE PRECISION;   -- v3: 비중 기준
    v_trust_cap        DOUBLE PRECISION;   -- v3: 신뢰도 상한
    v_trust_basis      DOUBLE PRECISION;   -- v3: 신뢰도 기준 편수

    v_result           JSONB;
    v_rates_missing    BOOLEAN;            -- v3: 검색 문장 안에서 기준 비율을 읽지 못함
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
            'region', 'offer_type', 'relevance_limit', 'famous_limit',
            'reference_titles', 'reference_weight', 'exclude_titles'   -- V21(3.5절)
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
    IF p_spec->>'contract_version' IS DISTINCT FROM 'rag-search-v3' THEN   -- v3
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
            -- V23: 유형 조건 content_types를 받는다(3.4절).
            WHERE k NOT IN ('group_option_id', 'selected_option_ids', 'media_types', 'must_genre_ids', 'any_genre_ids',
                            'content_types')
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
        -- V23: content_types의 형식(3.4절). 키가 있을 때만 본다. 키가 있어야 하는지는 매핑 규칙과 대조하는
        -- 10)에서 본다. 1개 이상, 문자열, 네 값 가운데 하나, 중복 없음. 원소의 타입을 먼저 확인한 뒤에 값을
        -- 비교한다(null은 NOT IN과 = 비교를 통과하기 때문이다).
        IF v_grp->'content_types' IS NOT NULL THEN
            IF jsonb_typeof(v_grp->'content_types') IS DISTINCT FROM 'array'
                OR jsonb_array_length(v_grp->'content_types') NOT BETWEEN 1 AND 4
            THEN
                RAISE EXCEPTION 'content_types는 원소가 1~4개인 배열이어야 합니다'
                    USING ERRCODE = '22023', DETAIL = c_invalid;
            END IF;
            IF EXISTS (SELECT 1 FROM jsonb_array_elements(v_grp->'content_types') ct
                       WHERE jsonb_typeof(ct) IS DISTINCT FROM 'string')
            THEN
                RAISE EXCEPTION 'content_types에 문자열이 아닌 값이 있습니다' USING ERRCODE = '22023', DETAIL = c_invalid;
            END IF;
            IF EXISTS (SELECT 1 FROM jsonb_array_elements_text(v_grp->'content_types') ct
                       WHERE ct NOT IN ('MOVIE', 'ANIMATION', 'VARIETY', 'FACTUAL'))
                OR (SELECT count(*) FROM jsonb_array_elements_text(v_grp->'content_types')) IS DISTINCT FROM
                   (SELECT count(DISTINCT ct) FROM jsonb_array_elements_text(v_grp->'content_types') ct)
            THEN
                RAISE EXCEPTION 'content_types에 받지 않는 값이나 중복된 값이 있습니다'
                    USING ERRCODE = '22023', DETAIL = c_invalid;
            END IF;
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

    -- 문자열 배열 조건 5종: 1~100개, 문자열, 형식, 중복 없음. v3: countries_none, languages_none을 더했다.
    FOREACH v_key IN ARRAY ARRAY['countries', 'languages', 'people', 'countries_none', 'languages_none'] LOOP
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
                          WHEN 'countries_none' THEN s !~ '^[A-Z]{2}$'
                          WHEN 'languages_none' THEN s !~ '^[a-z]{2}$'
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
    -- v3: 뺄 나라·원어(3.3절, 3.4절). 고른 값과 뺄 값에 같은 코드가 있으면 두 조건을 함께 만족하는 작품이
    -- 없으므로 거절한다.
    IF v_filters ? 'countries_none' THEN
        v_countries_none := ARRAY(SELECT jsonb_array_elements_text(v_filters->'countries_none'));
        IF v_countries && v_countries_none THEN
            RAISE EXCEPTION 'filters.countries와 countries_none에 같은 국가가 있습니다'
                USING ERRCODE = '22023', DETAIL = c_invalid;
        END IF;
    END IF;
    IF v_filters ? 'languages_none' THEN
        v_languages_none := ARRAY(SELECT jsonb_array_elements_text(v_filters->'languages_none'));
        IF v_languages && v_languages_none THEN
            RAISE EXCEPTION 'filters.languages와 languages_none에 같은 원어가 있습니다'
                USING ERRCODE = '22023', DETAIL = c_invalid;
        END IF;
    END IF;
    IF v_filters ? 'people' THEN
        -- 이름은 띄어쓰기를 없애고 소문자로 맞춘 뒤 정확히 같은지 본다(3.1절). 두 배열은 같은 순서다.
        SELECT array_agg(s ORDER BY ord), array_agg(lower(regexp_replace(s, '\s', '', 'g')) ORDER BY ord)
        INTO v_people_raw, v_people_norm
        FROM jsonb_array_elements_text(v_filters->'people') WITH ORDINALITY AS p(s, ord);
    END IF;

    -- 7) v3: preference(3.1절, 3.2절). 여섯 키가 모두 필수다. 시대 키(release_date_ranges, era_enabled)는
    --    모르는 키로 거절한다.
    IF EXISTS (
        SELECT 1 FROM jsonb_object_keys(v_pref) k
        WHERE k NOT IN ('genre_ids', 'country_codes', 'clicks', 'ignored_content_ids',
                        'genre_enabled', 'country_enabled')
    ) THEN
        RAISE EXCEPTION 'preference에 허용되지 않은 키가 있습니다' USING ERRCODE = '22023', DETAIL = c_invalid;
    END IF;
    v_clicks := v_pref->'clicks';
    v_ignored_raw := v_pref->'ignored_content_ids';
    IF jsonb_typeof(v_pref->'genre_ids') IS DISTINCT FROM 'array'
        OR jsonb_typeof(v_pref->'country_codes') IS DISTINCT FROM 'array'
        OR jsonb_typeof(v_clicks) IS DISTINCT FROM 'array'
        OR jsonb_typeof(v_ignored_raw) IS DISTINCT FROM 'array'
        OR jsonb_typeof(v_pref->'genre_enabled') IS DISTINCT FROM 'boolean'
        OR jsonb_typeof(v_pref->'country_enabled') IS DISTINCT FROM 'boolean'
    THEN
        RAISE EXCEPTION 'preference의 필드가 없거나 타입이 다릅니다' USING ERRCODE = '22023', DETAIL = c_invalid;
    END IF;
    IF jsonb_array_length(v_pref->'genre_ids') > 100 OR jsonb_array_length(v_pref->'country_codes') > 100
        OR jsonb_array_length(v_clicks) > 30 OR jsonb_array_length(v_ignored_raw) > 200
    THEN
        RAISE EXCEPTION 'preference의 배열 길이가 상한을 벗어났습니다' USING ERRCODE = '22023', DETAIL = c_invalid;
    END IF;
    -- genre_ids: v2와 같다.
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
    -- country_codes: filters.countries와 같은 형식이다. 빈 배열은 받는다.
    IF EXISTS (SELECT 1 FROM jsonb_array_elements(v_pref->'country_codes') s
               WHERE jsonb_typeof(s) IS DISTINCT FROM 'string') THEN
        RAISE EXCEPTION 'preference.country_codes에 문자열이 아닌 값이 있습니다' USING ERRCODE = '22023', DETAIL = c_invalid;
    END IF;
    IF EXISTS (SELECT 1 FROM jsonb_array_elements_text(v_pref->'country_codes') s WHERE s !~ '^[A-Z]{2}$')
        OR (SELECT count(*) FROM jsonb_array_elements_text(v_pref->'country_codes')) IS DISTINCT FROM
           (SELECT count(DISTINCT x) FROM jsonb_array_elements_text(v_pref->'country_codes') x)
    THEN
        RAISE EXCEPTION 'preference.country_codes에 형식이 틀린 값이나 중복 원소가 있습니다'
            USING ERRCODE = '22023', DETAIL = c_invalid;
    END IF;
    -- clicks: 원소는 {content_id, weight} 두 키만 있는 object다. content_id는 UUID, weight는 1~100의 정수다.
    IF EXISTS (SELECT 1 FROM jsonb_array_elements(v_clicks) e WHERE jsonb_typeof(e) IS DISTINCT FROM 'object') THEN
        RAISE EXCEPTION 'preference.clicks 원소가 object가 아닙니다' USING ERRCODE = '22023', DETAIL = c_invalid;
    END IF;
    IF EXISTS (SELECT 1 FROM jsonb_array_elements(v_clicks) e, jsonb_object_keys(e) k
               WHERE k NOT IN ('content_id', 'weight')) THEN
        RAISE EXCEPTION 'preference.clicks 원소에 허용되지 않은 키가 있습니다' USING ERRCODE = '22023', DETAIL = c_invalid;
    END IF;
    IF EXISTS (SELECT 1 FROM jsonb_array_elements(v_clicks) e
               WHERE jsonb_typeof(e->'content_id') IS DISTINCT FROM 'string'
                  OR jsonb_typeof(e->'weight') IS DISTINCT FROM 'number') THEN
        RAISE EXCEPTION 'preference.clicks 원소의 content_id/weight가 없거나 타입이 다릅니다'
            USING ERRCODE = '22023', DETAIL = c_invalid;
    END IF;
    -- weight는 자릿수를 먼저 제한해 ::INTEGER 캐스트가 넘치지 않게 한다(relevance_limit과 같은 방식).
    IF EXISTS (SELECT 1 FROM jsonb_array_elements(v_clicks) e
               WHERE (e->>'content_id') !~* c_uuid
                  OR (e->>'weight') !~ '^[0-9]{1,3}$'
                  OR (e->>'weight')::INTEGER NOT BETWEEN 1 AND 100) THEN
        RAISE EXCEPTION 'preference.clicks의 content_id가 UUID가 아니거나 weight가 1~100의 정수가 아닙니다'
            USING ERRCODE = '22023', DETAIL = c_invalid;
    END IF;
    -- ignored_content_ids: UUID 문자열, 중복 없음
    IF EXISTS (SELECT 1 FROM jsonb_array_elements(v_ignored_raw) t WHERE jsonb_typeof(t) IS DISTINCT FROM 'string') THEN
        RAISE EXCEPTION 'preference.ignored_content_ids에 문자열이 아닌 값이 있습니다'
            USING ERRCODE = '22023', DETAIL = c_invalid;
    END IF;
    IF EXISTS (SELECT 1 FROM jsonb_array_elements_text(v_ignored_raw) t WHERE t !~* c_uuid)
        OR (SELECT count(*) FROM jsonb_array_elements_text(v_ignored_raw)) IS DISTINCT FROM
           (SELECT count(DISTINCT lower(x)) FROM jsonb_array_elements_text(v_ignored_raw) x)
    THEN
        RAISE EXCEPTION 'preference.ignored_content_ids에 UUID가 아닌 값이나 중복 원소가 있습니다'
            USING ERRCODE = '22023', DETAIL = c_invalid;
    END IF;
    -- clicks 안의 중복 ID와, clicks와 ignored_content_ids에 함께 있는 ID는 요약을 만드는 쪽의 오류이므로
    -- 고치지 않고 거절한다(3.1절).
    v_click_ids := ARRAY(SELECT (e->>'content_id')::UUID
                         FROM jsonb_array_elements(v_clicks) WITH ORDINALITY AS c(e, ord) ORDER BY ord);
    v_click_weights := ARRAY(SELECT (e->>'weight')::INTEGER
                             FROM jsonb_array_elements(v_clicks) WITH ORDINALITY AS c(e, ord) ORDER BY ord);
    v_ignored_ids := ARRAY(SELECT x::UUID FROM jsonb_array_elements_text(v_ignored_raw) x);
    IF (SELECT count(DISTINCT x) FROM unnest(v_click_ids) x) <> cardinality(v_click_ids) THEN
        RAISE EXCEPTION 'preference.clicks에 같은 content_id가 있습니다' USING ERRCODE = '22023', DETAIL = c_invalid;
    END IF;
    IF v_click_ids && v_ignored_ids THEN
        RAISE EXCEPTION 'preference.clicks와 ignored_content_ids에 같은 ID가 있습니다'
            USING ERRCODE = '22023', DETAIL = c_invalid;
    END IF;
    v_pref_genres := ARRAY(SELECT g::INTEGER FROM jsonb_array_elements_text(v_pref->'genre_ids') g);
    v_pref_countries := ARRAY(SELECT jsonb_array_elements_text(v_pref->'country_codes'));
    v_genre_on := (v_pref->>'genre_enabled')::BOOLEAN;
    v_country_on := (v_pref->>'country_enabled')::BOOLEAN;

    -- 8) 공개일 구간(release_date_ranges): 형식과 실제 날짜, from <= to. v3: preference에는 시대가 없다.
    FOR v_era IN SELECT * FROM jsonb_array_elements(v_eras) LOOP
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

    -- 8-1) V21: 기준 작품과 제목 제외의 형식(3.5절, 3.3절). 여기서는 형식만 본다. 제목으로 작품을 찾는 일은
    --      다른 입력 검사를 모두 통과한 뒤 12)의 문장 안에서 한다. 제목을 먼저 찾으면 틀린 입력이 있는
    --      요청이 "기준 작품을 찾지 못함"의 정상 응답으로 끝나기 때문이다.
    v_has_ref := p_spec ? 'reference_titles';
    v_has_ex := p_spec ? 'exclude_titles';
    IF v_has_ref IS DISTINCT FROM (p_spec ? 'reference_weight') THEN
        RAISE EXCEPTION 'reference_titles와 reference_weight는 함께 넣거나 함께 생략해야 합니다'
            USING ERRCODE = '22023', DETAIL = c_invalid;
    END IF;
    IF v_has_ref THEN
        IF jsonb_typeof(p_spec->'reference_weight') IS DISTINCT FROM 'number' THEN
            RAISE EXCEPTION 'reference_weight가 숫자가 아닙니다' USING ERRCODE = '22023', DETAIL = c_invalid;
        END IF;
        -- jsonb의 숫자는 numeric이라 이 캐스트는 넘치지 않는다. 범위를 본 뒤에 double precision으로 바꾼다.
        IF (p_spec->'reference_weight')::NUMERIC NOT BETWEEN 0 AND 1 THEN
            RAISE EXCEPTION 'reference_weight가 0~1을 벗어났습니다' USING ERRCODE = '22023', DETAIL = c_invalid;
        END IF;
        v_ref_weight := (p_spec->'reference_weight')::NUMERIC::DOUBLE PRECISION;
    END IF;
    -- 제목 배열 2종: reference_titles는 1~3개, exclude_titles는 1~100개. 제목은 문자열, 1~200자, 중복 없음.
    -- 중복은 인물 이름처럼 요청의 문자열 그대로 비교한다. 띄어쓰기를 없애면 빈 글자가 되는 제목은 대조할
    -- 글자가 없으므로 거절한다.
    FOREACH v_key IN ARRAY ARRAY['reference_titles', 'exclude_titles'] LOOP
        CONTINUE WHEN NOT p_spec ? v_key;
        v_val := p_spec->v_key;
        IF jsonb_typeof(v_val) IS DISTINCT FROM 'array' THEN
            RAISE EXCEPTION '%가 배열이 아닙니다', v_key USING ERRCODE = '22023', DETAIL = c_invalid;
        END IF;
        IF jsonb_array_length(v_val) NOT BETWEEN 1 AND (CASE v_key WHEN 'reference_titles' THEN 3 ELSE 100 END) THEN
            RAISE EXCEPTION '%의 길이가 허용 범위를 벗어났습니다', v_key USING ERRCODE = '22023', DETAIL = c_invalid;
        END IF;
        IF EXISTS (SELECT 1 FROM jsonb_array_elements(v_val) s WHERE jsonb_typeof(s) IS DISTINCT FROM 'string') THEN
            RAISE EXCEPTION '%에 문자열이 아닌 값이 있습니다', v_key USING ERRCODE = '22023', DETAIL = c_invalid;
        END IF;
        IF (SELECT count(*) FROM jsonb_array_elements_text(v_val)) IS DISTINCT FROM
           (SELECT count(DISTINCT x) FROM jsonb_array_elements_text(v_val) x)
            OR EXISTS (
                SELECT 1 FROM jsonb_array_elements_text(v_val) s
                WHERE char_length(s) NOT BETWEEN 1 AND 200 OR regexp_replace(s, '\s', '', 'g') = ''
            )
        THEN
            RAISE EXCEPTION '%에 길이가 틀린 제목, 띄어쓰기만 있는 제목, 중복 원소가 있습니다', v_key
                USING ERRCODE = '22023', DETAIL = c_invalid;
        END IF;
    END LOOP;
    -- 제목은 인물 이름과 같은 방식으로 맞춘다: 띄어쓰기를 없애고 소문자로(3.5절).
    IF v_has_ref THEN
        SELECT array_agg(s ORDER BY ord), array_agg(lower(regexp_replace(s, '\s', '', 'g')) ORDER BY ord)
        INTO v_ref_raw, v_ref_norm
        FROM jsonb_array_elements_text(p_spec->'reference_titles') WITH ORDINALITY AS t(s, ord);
    END IF;
    IF v_has_ex THEN
        SELECT array_agg(s ORDER BY ord), array_agg(lower(regexp_replace(s, '\s', '', 'g')) ORDER BY ord)
        INTO v_ex_raw, v_ex_norm
        FROM jsonb_array_elements_text(p_spec->'exclude_titles') WITH ORDINALITY AS t(s, ord);
    END IF;
    v_title_norms := coalesce(v_ref_norm, '{}'::TEXT[]) || coalesce(v_ex_norm, '{}'::TEXT[]);

    -- 9) 정책. v3의 식을 쓰는 활성 정책만 받는다(1절). v1·v2의 정책 이름을 넣으면 거절한다.
    SELECT semantic_weight, quality_weight, preference_weight, preference_genre_weight, preference_country_weight,
           click_boost_cap, click_min_count, click_share_basis, click_trust_cap, click_trust_basis,
           is_active, cosine_transform
    INTO v_policy
    FROM rag.rerank_policies WHERE policy_version = v_policy_version;
    IF NOT FOUND OR NOT v_policy.is_active OR v_policy.cosine_transform IS DISTINCT FROM 'minmax_pool_v3' THEN
        RAISE EXCEPTION 'policy_version을 찾을 수 없거나 비활성이거나 v3의 정책이 아닙니다'
            USING ERRCODE = '22023', DETAIL = '{"domain_code":"POLICY_VERSION_UNAVAILABLE"}';
    END IF;
    v_w_sem := v_policy.semantic_weight;
    v_w_pop := v_policy.quality_weight;
    v_w_pref := v_policy.preference_weight;
    v_w_genre := v_policy.preference_genre_weight;
    v_w_country := v_policy.preference_country_weight;
    v_boost_cap := v_policy.click_boost_cap;
    v_min_count := v_policy.click_min_count;
    v_share_basis := v_policy.click_share_basis;
    v_trust_cap := v_policy.click_trust_cap;
    v_trust_basis := v_policy.click_trust_basis;

    -- v3: 기준 비율 표가 비어 있으면 거절한다(4.4절, 6절). 클릭 점수를 모두 0으로 두고 검색하면 잘못된 결과가
    -- 정상처럼 나가기 때문이다. 검색에 쓰는 기준 비율은 12)의 문장 안에서 다시 읽는다(같은 snapshot).
    IF NOT EXISTS (SELECT 1 FROM rag.preference_base_rates) THEN
        RAISE EXCEPTION '기준 비율 표(rag.preference_base_rates)가 비어 있습니다'
            USING ERRCODE = '22023', DETAIL = '{"domain_code":"POLICY_VERSION_UNAVAILABLE"}';
    END IF;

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

        SELECT media_types, must_genre_ids, content_types INTO v_group_rule
        FROM catalog.mapping_group_rules
        WHERE mapping_version = v_mapping_version
          AND group_option_id = (v_grp->>'group_option_id')::UUID;
        IF NOT FOUND OR to_jsonb(v_group_rule.media_types) IS DISTINCT FROM v_grp->'media_types'
                     OR to_jsonb(v_group_rule.must_genre_ids) IS DISTINCT FROM v_grp->'must_genre_ids' THEN
            RAISE EXCEPTION 'group rule differs from mapping snapshot'
                USING ERRCODE = '22023', DETAIL = '{"domain_code":"MAPPING_VERSION_MISMATCH"}';
        END IF;
        -- V23: 유형 조건의 대조(3.4절). 규칙에 유형 조건이 없는 매핑 버전(genre-map-v1)은 이 키를 받지 않고,
        -- 있는 매핑 버전(genre-map-v2)은 이 키가 꼭 있어야 한다. 값은 순서를 보지 않고 비교한다.
        IF v_group_rule.content_types IS NULL THEN
            IF v_grp->'content_types' IS NOT NULL THEN
                RAISE EXCEPTION 'content_types is not part of this mapping version'
                    USING ERRCODE = '22023', DETAIL = '{"domain_code":"MAPPING_VERSION_MISMATCH"}';
            END IF;
        ELSIF v_grp->'content_types' IS NULL
            OR ARRAY(SELECT ct FROM unnest(v_group_rule.content_types) ct ORDER BY ct) IS DISTINCT FROM
               ARRAY(SELECT ct FROM jsonb_array_elements_text(v_grp->'content_types') ct ORDER BY ct)
        THEN
            RAISE EXCEPTION 'content_types differs from mapping snapshot'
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
    -- V21: exclude_titles는 excluded_content_ids처럼 조건이다. reference_titles는 질의를 바꾸는 입력이라
    -- 조건이 아니다(3.5절).
    IF v_has_ex THEN v_applied := v_applied || 'exclude_titles'::TEXT; END IF;
    -- V21: 정렬은 DB의 정렬 규칙과 무관하게 바이트 순서로 한다. exclude_titles와 excluded_content_ids는
    -- 정렬 규칙에 따라 순서가 달라지는 첫 이름 쌍이다. 기존 이름들의 순서는 달라지지 않는다.
    v_applied := ARRAY(SELECT x FROM unnest(v_applied) x ORDER BY x COLLATE "C");

    -- 12) 검색. 한 문장이므로 모든 CTE가 같은 snapshot을 본다.
    WITH title_hit AS MATERIALIZED (
        -- V21(3.5절): 요청의 제목(기준·제외)과 일치한 작품. 제목·원제(pri 0)와 별칭 제목(pri 1)을 본다.
        -- 찾는 범위는 이 함수가 후보로 돌려줄 수 있는 작품이다: 검색 가능, 성인물 아님, 활성 벡터 있음.
        -- 요청의 다른 조건(종류, 장르, OTT 등)은 제목을 찾을 때 적용하지 않는다.
        -- 제목 입력이 없으면 첫 조건이 거짓이라 표를 읽지 않는다.
        SELECT c.content_id, c.vote_count, n.norm, min(n.pri) AS pri
        FROM catalog.contents c
        CROSS JOIN LATERAL (
            SELECT lower(regexp_replace(c.title, '\s', '', 'g')) AS norm, 0 AS pri
            UNION ALL
            SELECT lower(regexp_replace(c.original_title, '\s', '', 'g')), 0
            UNION ALL
            SELECT lower(regexp_replace(a.title, '\s', '', 'g')), 1
            FROM catalog.content_alternative_titles a WHERE a.content_id = c.content_id
        ) n
        WHERE (v_has_ref OR v_has_ex)
          AND c.is_searchable AND NOT c.is_adult
          AND n.norm = ANY (v_title_norms)
          AND EXISTS (
              SELECT 1 FROM rag.content_search_documents d
              JOIN rag.content_embeddings e ON e.document_id = d.document_id AND e.is_active AND e.status = 'completed'
                  AND e.embedding_model = v_profile->>'model'
                  AND e.document_format = v_profile->>'document_format'
                  AND e.task_type = v_profile->>'document_task'
              WHERE d.content_id = c.content_id AND d.generation_status = 'completed')
        GROUP BY c.content_id, c.vote_count, n.norm
    ),
    ref_pick AS MATERIALIZED (
        -- 기준 제목마다 한 편: 제목·원제가 맞은 작품이 먼저, 그 안에서 투표 수가 많은 쪽, 그래도 같으면
        -- content_id가 작은 쪽. 찾지 못한 제목은 content_id가 null이다.
        SELECT r.ord, r.raw,
               (SELECT h.content_id FROM title_hit h WHERE h.norm = r.norm
                ORDER BY h.pri ASC, h.vote_count DESC, h.content_id ASC LIMIT 1) AS content_id
        FROM unnest(v_ref_raw, v_ref_norm) WITH ORDINALITY AS r(raw, norm, ord)
    ),
    ref_elem AS (
        -- 기준 작품의 저장된 벡터를 원소로 푼다. 서로 다른 제목이 같은 작품을 가리키면 한 번만 넣는다.
        -- pgvector에는 벡터에 수를 곱하는 연산이 없어서 원소 단위로 계산한다.
        SELECT rc.content_id, u.i, u.x::DOUBLE PRECISION AS x
        FROM (SELECT DISTINCT content_id FROM ref_pick WHERE content_id IS NOT NULL) rc
        JOIN rag.content_search_documents d ON d.content_id = rc.content_id AND d.generation_status = 'completed'
        JOIN rag.content_embeddings e ON e.document_id = d.document_id AND e.is_active AND e.status = 'completed'
            AND e.embedding_model = v_profile->>'model'
            AND e.document_format = v_profile->>'document_format'
            AND e.task_type = v_profile->>'document_task'
        CROSS JOIN LATERAL unnest(e.embedding::REAL[]) WITH ORDINALITY AS u(x, i)
    ),
    ref_unit AS (
        -- 작품마다 길이 1로 맞춘다. 길이가 0인 벡터는 맞출 수 없어 0으로 둔다.
        SELECT i, coalesce(x / nullif(sqrt(sum(x * x) OVER (PARTITION BY content_id)), 0), 0) AS ux
        FROM ref_elem
    ),
    -- r: 길이 1로 맞춘 벡터들의 산술 평균. 평균을 낸 뒤 다시 길이를 맞추지 않는다.
    ref_mean AS (SELECT i, avg(ux) AS r FROM ref_unit GROUP BY i),
    mixed AS (
        -- v = (1 - reference_weight) × q + reference_weight × r. q는 질의 벡터를 길이 1로 맞춘 것이다.
        SELECT m.i, (1 - v_ref_weight) * (q.x::DOUBLE PRECISION / v_norm) + v_ref_weight * m.r AS v
        FROM ref_mean m
        JOIN unnest(p_query_embedding::REAL[]) WITH ORDINALITY AS q(x, i) ON q.i = m.i
    ),
    mix_stat AS (SELECT sqrt(sum(v * v)) AS nrm FROM mixed),
    qv AS MATERIALIZED (
        -- 검색에 쓰는 질의 벡터. 기준 작품이 없으면 받은 질의 벡터 그대로다(반환이 V19와 같다).
        --   run: 기준 제목을 하나도 찾지 못했으면 false다. 검색하지 않고 빈 목록을 돌려준다.
        --   degenerate: 섞은 벡터의 길이가 1e-6 이하라 길이를 맞출 수 없다. 문장이 끝난 뒤 거절한다.
        SELECT CASE
                   WHEN NOT v_has_ref THEN p_query_embedding
                   WHEN s.nrm > 1e-6 THEN
                       (SELECT array_agg((m.v / s.nrm)::REAL ORDER BY m.i) FROM mixed m)::catalog.vector(1024)
               END AS v,
               NOT v_has_ref OR EXISTS (SELECT 1 FROM ref_pick WHERE content_id IS NOT NULL) AS run,
               v_has_ref AND EXISTS (SELECT 1 FROM ref_pick WHERE content_id IS NOT NULL)
                   AND coalesce(s.nrm <= 1e-6, true) AS degenerate
        FROM mix_stat s
    ),
    -- v3(4.2절, 4.3절): 클릭 장르 점수와 클릭 국가 점수. 요청마다 많아야 230편이라 작품 수와 관계없이 작다.
    click_in AS MATERIALIZED (
        -- 요약의 작품 가운데 작품 표에 있는 작품만 센다. 검색 가능 표시는 보지 않는다(3.1절).
        SELECT c.content_id, k.weight
        FROM unnest(v_click_ids, v_click_weights) AS k(content_id, weight)
        JOIN catalog.contents c ON c.content_id = k.content_id
    ),
    ignored_in AS MATERIALIZED (
        SELECT c.content_id
        FROM unnest(v_ignored_ids) AS i(content_id)
        JOIN catalog.contents c ON c.content_id = i.content_id
    ),
    click_stat AS MATERIALIZED (
        -- 누른 작품 수, 전체 무게, 신뢰도(4.3절). 온보딩 값이 있는 항목만 신뢰도 상한을 둔다.
        SELECT count(*) AS clicked_count,
               coalesce(sum(weight), 0) AS total_weight,
               least(CASE WHEN cardinality(v_pref_genres) > 0 THEN v_trust_cap ELSE 1 END,
                     count(*) / v_trust_basis) AS genre_trust,
               least(CASE WHEN cardinality(v_pref_countries) > 0 THEN v_trust_cap ELSE 1 END,
                     count(*) / v_trust_basis) AS country_trust
        FROM click_in
    ),
    base_rates AS MATERIALIZED (
        SELECT dimension, key, content_count::DOUBLE PRECISION / total_count AS rate, counted_at
        FROM rag.preference_base_rates
    ),
    click_keys AS (
        -- 작품마다 장르 키와 국가. UNION이 같은 작품의 같은 키를 하나로 합치므로, 같은 묶음의 번호가 두 개
        -- 붙은 작품(예: 14와 878)도 한 번만 센다. 누른 작품의 무게는 weight, 관심 없음은 −1이다.
        SELECT 'genre'::TEXT AS dimension, rag.preference_genre_key(cg.genre_id)::TEXT AS key,
               ci.content_id, ci.weight AS w, 1 AS clicked
        FROM click_in ci JOIN catalog.content_genres cg ON cg.content_id = ci.content_id
        UNION
        SELECT 'genre', rag.preference_genre_key(cg.genre_id)::TEXT, ii.content_id, -1, 0
        FROM ignored_in ii JOIN catalog.content_genres cg ON cg.content_id = ii.content_id
        UNION
        SELECT 'country', cc.country_code, ci.content_id, ci.weight, 1
        FROM click_in ci JOIN catalog.content_countries cc ON cc.content_id = ci.content_id
        UNION
        SELECT 'country', cc.country_code, ii.content_id, -1, 0
        FROM ignored_in ii JOIN catalog.content_countries cc ON cc.content_id = ii.content_id
    ),
    click_agg AS (
        SELECT dimension, key, sum(w) AS w, sum(clicked) AS clicked FROM click_keys GROUP BY dimension, key
    ),
    click_score AS MATERIALIZED (
        -- 점수 = min((배율 − 1) ÷ (상한 배율 − 1), 클릭 비율 ÷ 비중 기준, 1). 클릭 비율 = 무게 ÷ 전체 무게,
        -- 배율 = 클릭 비율 ÷ 기준 비율. 배율이 1 이하이면 첫 항이 0 이하라서 greatest가 0으로 둔다.
        -- 전체 무게가 0, 무게가 0 이하, 누른 작품이 최소 편수보다 적음, 기준 비율이 없음이면 0이다.
        SELECT a.dimension, a.key,
               CASE
                   WHEN s.total_weight = 0 OR a.w <= 0 OR a.clicked < v_min_count OR r.rate IS NULL OR r.rate = 0
                       THEN 0::DOUBLE PRECISION
                   ELSE greatest(0::DOUBLE PRECISION, least(
                            (a.w::DOUBLE PRECISION / s.total_weight / r.rate - 1) / (v_boost_cap - 1),
                            a.w::DOUBLE PRECISION / s.total_weight / v_share_basis,
                            1::DOUBLE PRECISION))
               END AS score
        FROM click_agg a
        CROSS JOIN click_stat s
        LEFT JOIN base_rates r ON r.dimension = a.dimension AND r.key = a.key
    ),
    base AS MATERIALIZED (
        -- 검색 가능한 작품 전체. 인지도의 분모와 검색 전 조건이 이 집합에서 나온다.
        SELECT c.content_id, c.media_type, c.content_type, c.title, c.overview, c.original_language, c.vote_count,
               c.is_adult, c.initial_release_date,
               coalesce(extract(YEAR FROM c.initial_release_date)::INTEGER, c.release_year) AS year,
               m.runtime_minutes, m.collection_id,
               t.number_of_seasons AS seasons, t.number_of_episodes AS episodes,
               CASE c.media_type WHEN 'movie' THEN m.certification_kr_normalized
                                 ELSE t.certification_normalized END AS rating,
               g.genre_ids,
               -- V23: TV 종류의 판정(3.1절, 2026-12-01 변경). 작품의 유형 값만 본다. 매핑 버전을 보지 않으므로
               -- genre-map-v1 요청에도 적용된다. content_type은 NOT NULL이다. 계약의 네 값이 아닌 유형(공연
               -- STAGE)은 지금 작품이 없고, 생기면 other로 본다(계약에 없어서 이 구현이 정했다).
               CASE
                   WHEN c.media_type <> 'tv' THEN NULL
                   WHEN c.content_type = 'VARIETY' THEN 'variety'
                   WHEN c.content_type = 'MOVIE' THEN 'series'
                   ELSE 'other'
               END AS tv_kind,
               -- V26(이슈 #63): 화면 선택 장르 조건(filter_groups)의 일치 여부. 식은 V23의 filtered에 있던 것과
               -- 같고, 계산하는 위치만 옮겼다. filtered에 두면 DB가 이 조건의 비용을 크게 잡아 느린 결합 방식을
               -- 고른다. base는 한 번만 계산되고 결합 방식을 고를 일이 없다.
               (NOT v_has_groups OR EXISTS (
                   SELECT 1 FROM jsonb_array_elements(v_groups) AS grp
                   WHERE EXISTS (SELECT 1 FROM jsonb_array_elements_text(grp->'media_types') mt WHERE mt = c.media_type)
                     AND g.genre_ids @> ARRAY(SELECT x::INTEGER FROM jsonb_array_elements_text(grp->'must_genre_ids') x)
                     AND g.genre_ids && ARRAY(SELECT x::INTEGER FROM jsonb_array_elements_text(grp->'any_genre_ids') x)
                     -- V23: 유형 조건(3.4절). 키가 없는 그룹(genre-map-v1)은 유형을 보지 않는다.
                     AND (grp->'content_types' IS NULL
                          OR EXISTS (SELECT 1 FROM jsonb_array_elements_text(grp->'content_types') ct
                                     WHERE ct = c.content_type)))) AS group_ok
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
               -- V21: 기준 작품이 있으면 섞은 벡터로, 없으면 받은 질의 벡터로 유사도를 잰다.
               (1 - (e.embedding OPERATOR(catalog.<=>) qv.v))::DOUBLE PRECISION AS sim
               -- v3: 취향은 여기서 매기지 않는다. 상위 100편과 유명작 후보에만 cand_pref에서 매긴다(2절).
        FROM base b
        CROSS JOIN qv
        JOIN rag.content_search_documents d ON d.content_id = b.content_id AND d.generation_status = 'completed'
        JOIN rag.content_embeddings e ON e.document_id = d.document_id AND e.is_active AND e.status = 'completed'
            AND e.embedding_model = v_profile->>'model'
            AND e.document_format = v_profile->>'document_format'
            AND e.task_type = v_profile->>'document_task'
        WHERE NOT b.is_adult
          -- V21: 기준 제목을 하나도 찾지 못했거나 섞은 벡터를 만들 수 없으면 아무것도 뽑지 않는다.
          AND qv.run AND NOT qv.degenerate
          -- V21: 기준 제목이나 제외 제목과 일치한 작품은 전부 뺀다(고른 한 편만이 아니다).
          AND NOT EXISTS (SELECT 1 FROM title_hit th WHERE th.content_id = b.content_id)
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
          -- v3: 뺄 나라(3.3절). 국가가 하나라도 목록에 있으면 뺀다. 국가가 없는 작품은 통과한다.
          AND (v_countries_none IS NULL OR NOT EXISTS (
                  SELECT 1 FROM catalog.content_countries cc
                  WHERE cc.content_id = b.content_id AND cc.country_code = ANY (v_countries_none)))
          -- v3: 뺄 원어(3.4절). 원어가 없는 작품은 통과한다.
          AND (v_languages_none IS NULL OR b.original_language IS NULL
               OR NOT (b.original_language = ANY (v_languages_none)))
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
          -- 아래 세 조건은 v1과 같다. 단, V26부터 첫 조건(화면 선택 장르)은 base에서 계산한 group_ok만 본다
          -- (이슈 #63). 식은 v1과 같다.
          AND b.group_ok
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
        SELECT content_id, media_type, collection_id, vote_count, sim, genre_ids
        FROM filtered ORDER BY sim DESC, vote_count DESC, content_id ASC LIMIT 100
    ),
    -- 유명작 후보(4절): 유명작 기준을 넘는 작품 중 의미 유사도 상위 famous_limit × 3편 → 같은 collection은
    -- 한 편 → 남은 작품 안에서 정규화 → 정규화 의미 + 0.20 × 취향 → 관련도와 겹치는 작품 제외 → famous_limit편.
    -- 인지도 항은 없다. famous_limit이 0이면 LIMIT 0이라 아무것도 뽑지 않는다.
    -- v3: 취향을 매기기 전에 후보를 정해야 하므로 관련도 계산보다 앞에 둔다. 식은 v2와 같다.
    fam_pool AS (
        SELECT content_id, collection_id, vote_count, sim, genre_ids
        FROM filtered
        WHERE vote_count >= CASE
                  WHEN media_type = 'movie' THEN CASE WHEN original_language = 'ko' THEN 100 ELSE 1000 END
                  ELSE CASE WHEN original_language = 'ko' THEN 20 ELSE 200 END
              END
        ORDER BY sim DESC, vote_count DESC, content_id ASC LIMIT v_famous_limit * 3
    ),
    cand_pref AS MATERIALIZED (
        -- v3(4절): 취향 = 장르 비율 × 장르 항 + 국가 비율 × 국가 항. 꺼진 항목은 0이고 다시 나누지 않는다.
        --   장르 항 = (1 − 장르 신뢰도) × 온보딩 장르 일치 + 장르 신뢰도 × 클릭 장르 일치
        --   국가 항 = (1 − 국가 신뢰도) × 온보딩 국가 일치 + 국가 신뢰도 × 클릭 국가 일치
        -- 클릭 장르(국가) 일치는 작품의 장르 키(국가)들의 점수 가운데 가장 큰 값이다(4.2절).
        -- 상위 100편과 유명작 후보에만 매긴다(2절). 두 목록에 함께 든 작품은 한 번만 계산한다.
        SELECT c.content_id,
               v_w_genre * CASE WHEN v_genre_on THEN
                       (1 - s.genre_trust) * (c.genre_ids && v_pref_genres)::INTEGER
                       + s.genre_trust * coalesce((
                             SELECT max(cs.score) FROM click_score cs
                             WHERE cs.dimension = 'genre'
                               AND cs.key IN (SELECT rag.preference_genre_key(x)::TEXT FROM unnest(c.genre_ids) x)), 0)
                   ELSE 0 END
               + v_w_country * CASE WHEN v_country_on THEN
                       (1 - s.country_trust) * (EXISTS (
                             SELECT 1 FROM catalog.content_countries cc
                             WHERE cc.content_id = c.content_id AND cc.country_code = ANY (v_pref_countries)))::INTEGER
                       + s.country_trust * coalesce((
                             SELECT max(cs.score) FROM click_score cs
                             JOIN catalog.content_countries cc ON cc.country_code = cs.key
                             WHERE cs.dimension = 'country' AND cc.content_id = c.content_id), 0)
                   ELSE 0 END AS pref
        FROM (SELECT content_id, genre_ids FROM pool UNION SELECT content_id, genre_ids FROM fam_pool) c
        CROSS JOIN click_stat s
    ),
    pool_stats AS (SELECT min(sim) AS mn, max(sim) AS mx FROM pool),
    pool_scored AS (
        SELECT p.content_id, p.collection_id, p.vote_count, cp.pref,
               (p.sim - s.mn) / greatest(s.mx - s.mn, 1e-12::DOUBLE PRECISION) AS n_sem,
               ln(1 + p.vote_count::DOUBLE PRECISION) / greatest(dn.max_log, 1e-9::DOUBLE PRECISION) AS n_pop
        FROM pool p CROSS JOIN pool_stats s JOIN denom dn ON dn.media_type = p.media_type
        JOIN cand_pref cp ON cp.content_id = p.content_id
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
    fam_dedup AS (
        SELECT *, row_number() OVER (PARTITION BY collection_id
                                     ORDER BY sim DESC, vote_count DESC, content_id ASC) AS rn
        FROM fam_pool
    ),
    fam_kept AS (SELECT * FROM fam_dedup WHERE collection_id IS NULL OR rn = 1),
    fam_stats AS (SELECT min(sim) AS mn, max(sim) AS mx FROM fam_kept),
    fam_scored AS (
        SELECT k.content_id, k.vote_count, cp.pref,
               (k.sim - s.mn) / greatest(s.mx - s.mn, 1e-12::DOUBLE PRECISION) AS n_sem
        FROM fam_kept k CROSS JOIN fam_stats s
        JOIN cand_pref cp ON cp.content_id = k.content_id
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
                           -- v3: 뺄 나라·원어와 일치한 값. 통과한 작품은 항상 빈 배열이다(3.3절, 3.4절).
                           'countries_none', to_jsonb(ARRAY(
                               SELECT cc.country_code FROM catalog.content_countries cc
                               WHERE cc.content_id = f.content_id AND cc.country_code = ANY (v_countries_none)
                               ORDER BY cc.country_code)),
                           'languages_none', to_jsonb(ARRAY(
                               SELECT l FROM unnest(v_languages_none) l WHERE l = f.original_language ORDER BY l)),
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
                           -- V21: 통과한 작품은 제외 제목과 일치하지 않으므로 항상 false다(5절).
                           'exclude_titles', EXISTS (
                               SELECT 1 FROM title_hit th
                               WHERE th.content_id = f.content_id AND th.norm = ANY (v_ex_norm)),
                           'filter_groups', to_jsonb(ARRAY(
                               SELECT grp->>'group_option_id'
                               FROM jsonb_array_elements(v_groups) WITH ORDINALITY AS gg(grp, ord)
                               WHERE EXISTS (SELECT 1 FROM jsonb_array_elements_text(grp->'media_types') mt
                                             WHERE mt = f.media_type)
                                 AND f.genre_ids @> ARRAY(
                                         SELECT x::INTEGER FROM jsonb_array_elements_text(grp->'must_genre_ids') x)
                                 AND f.genre_ids && ARRAY(
                                         SELECT x::INTEGER FROM jsonb_array_elements_text(grp->'any_genre_ids') x)
                                 -- V23: 유형 조건도 같은 식으로 본다.
                                 AND (grp->'content_types' IS NULL
                                      OR EXISTS (SELECT 1 FROM jsonb_array_elements_text(grp->'content_types') ct
                                                 WHERE ct = f.content_type))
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
        'contract_version', 'rag-search-v3',   -- v3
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
                'applied_filters', to_jsonb(v_applied)),
            -- v3(5절): 클릭 취향의 반영 근거. 모든 응답에 넣는다. 끄는 표시와 관계없이 4.3절의 신뢰도다.
            'preference_basis', (
                SELECT jsonb_build_object(
                    'clicked_count', s.clicked_count,
                    'genre_trust', s.genre_trust,
                    'country_trust', s.country_trust,
                    'base_rates_counted_at', (
                        SELECT to_char(min(counted_at) AT TIME ZONE 'UTC', 'YYYY-MM-DD"T"HH24:MI:SS"Z"')
                        FROM base_rates))
                FROM click_stat s)
        )
        -- V21(5절): title_matches는 제목 입력이 있는 요청의 응답에만 넣는다. 없는 요청의 metadata는 V19와
        -- 같다. reference와 exclude도 각각 그 입력이 있을 때만 넣고, 요청의 순서 그대로다.
        || CASE WHEN v_has_ref OR v_has_ex THEN jsonb_build_object('title_matches',
               CASE WHEN v_has_ref THEN jsonb_build_object('reference', (
                        SELECT jsonb_agg(jsonb_build_object('title', rp.raw, 'content_id', rp.content_id::TEXT)
                                         ORDER BY rp.ord)
                        FROM ref_pick rp))
                    ELSE '{}'::jsonb END
               || CASE WHEN v_has_ex THEN jsonb_build_object('exclude', (
                        SELECT jsonb_agg(jsonb_build_object('title', x.raw, 'content_ids', coalesce((
                                             SELECT jsonb_agg(h.content_id::TEXT ORDER BY h.content_id)
                                             FROM title_hit h WHERE h.norm = x.norm), '[]'::jsonb))
                                         ORDER BY x.ord)
                        FROM unnest(v_ex_raw, v_ex_norm) WITH ORDINALITY AS x(raw, norm, ord)))
                    ELSE '{}'::jsonb END)
           ELSE '{}'::jsonb END
    ), (SELECT degenerate FROM qv), NOT EXISTS (SELECT 1 FROM base_rates)
    INTO v_result, v_degenerate, v_rates_missing;

    -- v3: 9)의 확인 뒤에 다른 작업이 기준 비율 표를 비웠으면 이 문장은 빈 표를 본다. 그 결과는 내보내지 않는다.
    IF v_rates_missing THEN
        RAISE EXCEPTION '기준 비율 표(rag.preference_base_rates)가 비어 있습니다'
            USING ERRCODE = '22023', DETAIL = '{"domain_code":"POLICY_VERSION_UNAVAILABLE"}';
    END IF;

    -- V21: 섞은 벡터의 길이 판정만 기준 작품을 찾은 뒤에 한다(3.5절, 6절). 기준 작품의 벡터가 있어야
    -- 계산할 수 있기 때문이다. 질의 벡터만으로 검색하거나 "찾지 못함"으로 바꾸지 않는다.
    IF v_degenerate THEN
        RAISE EXCEPTION '기준 작품과 섞은 질의 벡터의 길이가 0에 가까워 검색할 수 없습니다'
            USING ERRCODE = '22023', DETAIL = c_invalid;
    END IF;

    RETURN v_result;
END $$;

-- 5) 권한과 소유권 ------------------------------------------------------------------------
-- V19와 같은 순서다. 함수가 아직 migration 계정 소유일 때 PUBLIC EXECUTE를 회수하고 호출자 역할에 EXECUTE를
-- 준 뒤, 소유권을 전용 소유자 역할로 옮긴다. 스키마 CREATE와 SET 멤버십은 이 블록 안에서만 주고 바로 회수한다.
--   - 소유자 역할: 새 표 rag.preference_base_rates의 SELECT, 장르 키 함수의 EXECUTE. 쓰기 권한은 주지 않는다.
--   - 호출자 역할: v3 함수의 EXECUTE만. 새 표와 두 보조 함수의 권한은 주지 않는다.
--   - 다시 세는 함수: PUBLIC EXECUTE를 회수해 소유자(이 마이그레이션의 계정)만 부를 수 있다.

REVOKE ALL ON FUNCTION rag.search_contents_v3(catalog.vector, jsonb) FROM PUBLIC;
REVOKE ALL ON FUNCTION rag.preference_genre_key(INTEGER) FROM PUBLIC;
REVOKE ALL ON FUNCTION rag.refresh_preference_base_rates() FROM PUBLIC;

DO $$
DECLARE
    definer_owner TEXT := current_database() || '_rag_search_definer';
    caller TEXT := current_database() || '_recommend_search';
BEGIN
    EXECUTE format('GRANT SELECT ON rag.preference_base_rates TO %I', definer_owner);
    EXECUTE format('GRANT EXECUTE ON FUNCTION rag.preference_genre_key(INTEGER) TO %I', definer_owner);
    EXECUTE format('GRANT EXECUTE ON FUNCTION rag.search_contents_v3(catalog.vector, jsonb) TO %I', caller);

    EXECUTE format('GRANT CREATE ON SCHEMA rag TO %I', definer_owner);
    EXECUTE format('GRANT %I TO %I WITH INHERIT FALSE, SET TRUE', definer_owner, current_user);
    EXECUTE format('ALTER FUNCTION rag.search_contents_v3(catalog.vector, jsonb) OWNER TO %I', definer_owner);
    EXECUTE format('REVOKE %I FROM %I', definer_owner, current_user);
    EXECUTE format('REVOKE CREATE ON SCHEMA rag FROM %I', definer_owner);
END $$;
