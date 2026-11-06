-- 적재 worker(kdt-ureka/ureka-ingest)용 권한과 검색 활성화 전용 경로.
-- 근거: ureka-docs db/erd-v1.1 03_Phase3_구현및검증_인계.md 3.1·3.2, 01_ERD_최종설계.md contents·content_embeddings 처리 규칙.
--
-- 1) 귀속 불변: 검색문서의 content_id, 벡터의 document_id는 생성 후 바꿀 수 없다.
-- 2) 콘텐츠당 활성 벡터 1개: 부모 콘텐츠를 잠그고 검사하는 trigger. 직접 DML도 이 검사를 지난다.
-- 3) catalog.refresh_content_searchability(content_id): 검색 가능 상태 재계산.
-- 4) rag.activate_embedding(embedding_id): 기존 활성 해제 → 새 완료 벡터 활성화 → 재계산을 한 트랜잭션에서.
-- 5) 적재 전용 역할 <DB 이름>_ingest_writer (NOLOGIN). 실제 로그인 사용자와 비밀번호는 인프라에서 만들고 이 역할을 부여한다.
--    역할은 DB 클러스터 전역이라, 같은 RDS에 dev·prod DB가 함께 있어도 섞이지 않게 DB 이름을 붙인다.
--    이 migration을 실행하는 계정에 CREATEROLE 권한이 필요하다.
--
-- 성인물 노출은 미결정이라 검색 가능 조건에 넣지 않는다.

-- 1) 귀속 불변 -------------------------------------------------------------

CREATE FUNCTION rag.forbid_owner_change() RETURNS trigger LANGUAGE plpgsql AS $$
BEGIN
    RAISE EXCEPTION '%.% 의 % 는 생성 후 바꿀 수 없습니다', TG_TABLE_SCHEMA, TG_TABLE_NAME, TG_ARGV[0]
        USING ERRCODE = 'integrity_constraint_violation';
END $$;

CREATE TRIGGER content_search_documents_content_immutable
    BEFORE UPDATE OF content_id ON rag.content_search_documents
    FOR EACH ROW WHEN (OLD.content_id IS DISTINCT FROM NEW.content_id)
    EXECUTE FUNCTION rag.forbid_owner_change('content_id');

CREATE TRIGGER content_embeddings_document_immutable
    BEFORE UPDATE OF document_id ON rag.content_embeddings
    FOR EACH ROW WHEN (OLD.document_id IS DISTINCT FROM NEW.document_id)
    EXECUTE FUNCTION rag.forbid_owner_change('document_id');

-- 2) 콘텐츠당 활성 벡터 1개 --------------------------------------------------
-- 벡터에는 document_id만 있어 부분 유일 인덱스로 "콘텐츠당 하나"를 보장할 수 없다(ERD 3.1).
-- 부모 콘텐츠 행을 잠근 뒤 같은 콘텐츠의 다른 활성 벡터를 찾는다. 동시 활성화는 이 잠금에서 줄을 선다.

CREATE FUNCTION rag.guard_single_active_embedding() RETURNS trigger LANGUAGE plpgsql AS $$
DECLARE
    owner_content UUID;
BEGIN
    SELECT d.content_id INTO owner_content FROM rag.content_search_documents d WHERE d.document_id = NEW.document_id;
    PERFORM 1 FROM catalog.contents c WHERE c.content_id = owner_content FOR UPDATE;
    IF EXISTS (
        SELECT 1
        FROM rag.content_embeddings e
        JOIN rag.content_search_documents d ON d.document_id = e.document_id
        WHERE d.content_id = owner_content AND e.is_active AND e.embedding_id <> NEW.embedding_id
    ) THEN
        RAISE EXCEPTION '콘텐츠 % 에 이미 활성 벡터가 있습니다', owner_content USING ERRCODE = 'unique_violation';
    END IF;
    RETURN NEW;
END $$;

CREATE TRIGGER content_embeddings_single_active
    BEFORE INSERT OR UPDATE OF is_active, document_id ON rag.content_embeddings
    FOR EACH ROW WHEN (NEW.is_active)
    EXECUTE FUNCTION rag.guard_single_active_embedding();

-- 3) 검색 가능 상태 재계산 ----------------------------------------------------
-- 조건(ERD contents 처리 규칙): 수동 숨김·정책 제외가 아님, 완료된 활성 벡터, 같은 유형 상세 행,
-- 활성 OTT의 현재 제공(초기 검색 범위 KR/flatrate). 바뀌지 않으면 쓰지 않는다. 반환값은 재계산 결과다.

CREATE FUNCTION catalog.refresh_content_searchability(target UUID) RETURNS BOOLEAN
    LANGUAGE plpgsql SECURITY DEFINER SET search_path = pg_catalog, pg_temp AS $$
DECLARE
    row_now RECORD;
    searchable BOOLEAN;
BEGIN
    SELECT c.media_type, c.manual_hidden, c.policy_excluded, c.is_searchable INTO row_now
    FROM catalog.contents c WHERE c.content_id = target FOR UPDATE;
    IF NOT FOUND THEN
        RAISE EXCEPTION '콘텐츠 % 가 없습니다', target USING ERRCODE = 'no_data_found';
    END IF;

    searchable := NOT row_now.manual_hidden AND NOT row_now.policy_excluded
        AND EXISTS (
            SELECT 1
            FROM rag.content_embeddings e
            JOIN rag.content_search_documents d ON d.document_id = e.document_id
            WHERE d.content_id = target AND d.generation_status = 'completed'
              AND e.is_active AND e.status = 'completed' AND e.embedding IS NOT NULL
        )
        AND CASE row_now.media_type
            WHEN 'movie' THEN EXISTS (SELECT 1 FROM catalog.movie_details m WHERE m.content_id = target)
            WHEN 'tv' THEN EXISTS (SELECT 1 FROM catalog.tv_series_details t WHERE t.content_id = target)
            ELSE false
        END
        AND EXISTS (
            SELECT 1
            FROM catalog.content_ott_availability a
            JOIN catalog.ott_providers p ON p.ott_provider_id = a.ott_provider_id
            WHERE a.content_id = target AND a.is_available AND p.is_active
              AND a.region = 'KR' AND a.offer_type = 'flatrate'
        );

    IF searchable AND NOT row_now.is_searchable THEN
        UPDATE catalog.contents SET is_searchable = true, search_excluded_at = NULL WHERE content_id = target;
    ELSIF NOT searchable AND row_now.is_searchable THEN
        UPDATE catalog.contents SET is_searchable = false, search_excluded_at = CURRENT_TIMESTAMP WHERE content_id = target;
    END IF;
    RETURN searchable;
END $$;

-- 4) 활성 벡터 전환 -----------------------------------------------------------
-- 순서(ERD 3.1): 벡터→문서→콘텐츠 해석, 콘텐츠 잠금, 상태 검증, 기존 활성 해제와 새 활성화, 검색 가능 상태 재계산.
-- 이미 활성인 벡터를 다시 넣어도 결과가 같다. 반환값은 재계산된 검색 가능 여부다.

CREATE FUNCTION rag.activate_embedding(target BIGINT) RETURNS BOOLEAN
    LANGUAGE plpgsql SECURITY DEFINER SET search_path = pg_catalog, pg_temp AS $$
DECLARE
    owner_content UUID;
    candidate RECORD;
BEGIN
    SELECT d.content_id INTO owner_content
    FROM rag.content_embeddings e JOIN rag.content_search_documents d ON d.document_id = e.document_id
    WHERE e.embedding_id = target;
    IF NOT FOUND THEN
        RAISE EXCEPTION '벡터 % 가 없습니다', target USING ERRCODE = 'no_data_found';
    END IF;

    PERFORM 1 FROM catalog.contents c WHERE c.content_id = owner_content FOR UPDATE;

    -- 잠근 뒤 다시 읽는다. 귀속은 trigger로 불변이라 콘텐츠는 그대로다.
    -- vector 확장의 설치 스키마(Flyway 기본 스키마 catalog)에 기대지 않도록 real[]로 바꿔 크기를 잰다.
    SELECT e.status, e.embedding IS NOT NULL AS has_vector,
           (SELECT sum(x * x) FROM unnest(e.embedding::real[]) AS x) AS norm, d.generation_status
    INTO candidate
    FROM rag.content_embeddings e JOIN rag.content_search_documents d ON d.document_id = e.document_id
    WHERE e.embedding_id = target
    FOR UPDATE OF e;

    IF candidate.status <> 'completed' OR NOT candidate.has_vector THEN
        RAISE EXCEPTION '완료되지 않은 벡터 % 는 활성화할 수 없습니다(status=%)', target, candidate.status
            USING ERRCODE = 'check_violation';
    END IF;
    IF candidate.generation_status <> 'completed' THEN
        RAISE EXCEPTION '검색문서가 완료되지 않아 벡터 % 를 활성화할 수 없습니다(generation_status=%)', target, candidate.generation_status
            USING ERRCODE = 'check_violation';
    END IF;
    -- pgvector는 NaN·무한대를 받지 않는다. 영벡터는 거리 계산이 무의미해 거절한다.
    IF candidate.norm IS NULL OR candidate.norm = 0 THEN
        RAISE EXCEPTION '영벡터 % 는 활성화할 수 없습니다', target USING ERRCODE = 'check_violation';
    END IF;

    UPDATE rag.content_embeddings e SET is_active = false
    FROM rag.content_search_documents d
    WHERE d.document_id = e.document_id AND d.content_id = owner_content AND e.is_active AND e.embedding_id <> target;

    UPDATE rag.content_embeddings SET is_active = true WHERE embedding_id = target AND NOT is_active;

    RETURN catalog.refresh_content_searchability(owner_content);
END $$;

REVOKE ALL ON FUNCTION catalog.refresh_content_searchability(UUID) FROM PUBLIC;
REVOKE ALL ON FUNCTION rag.activate_embedding(BIGINT) FROM PUBLIC;

-- 5) 적재 전용 역할 -----------------------------------------------------------
-- 쓸 수 있는 것: 작품·상세·연결표·인물·OTT 제공 상태, 검색문서·벡터, 적재 실행 기록.
-- 쓸 수 없는 것: 검색 가능 상태·수동 숨김·정책 제외(전용 함수와 운영 경로), 벡터 활성 여부(전환 함수),
--               작품 삭제(UUID는 재사용·삭제하지 않음), 최근 검색어·검색 집계·선택지 등 서비스 데이터.
-- 나중에 contents·content_embeddings에 열을 더하면 이 역할의 열 단위 권한도 함께 더해야 한다.

DO $$
DECLARE
    writer TEXT := current_database() || '_ingest_writer';
    contents_columns TEXT;
    embedding_columns TEXT;
BEGIN
    IF NOT EXISTS (SELECT 1 FROM pg_roles WHERE rolname = writer) THEN
        EXECUTE format('CREATE ROLE %I NOLOGIN', writer);
    END IF;

    EXECUTE format('GRANT CONNECT ON DATABASE %I TO %I', current_database(), writer);
    EXECUTE format('GRANT USAGE ON SCHEMA catalog, rag, ingest TO %I', writer);

    -- 기준 정보는 읽기만 한다.
    EXECUTE format('GRANT SELECT ON catalog.genres, catalog.countries, catalog.ott_providers TO %I', writer);

    -- 작품 원장: 검색 가능 상태·숨김·정책 열을 뺀 열만 넣고 고친다. 삭제는 없다.
    SELECT string_agg(quote_ident(column_name), ', ' ORDER BY ordinal_position) INTO contents_columns
    FROM information_schema.columns
    WHERE table_schema = 'catalog' AND table_name = 'contents'
      AND column_name NOT IN ('is_searchable', 'search_excluded_at', 'manual_hidden', 'policy_excluded');
    EXECUTE format('GRANT SELECT ON catalog.contents TO %I', writer);
    EXECUTE format('GRANT INSERT (%s), UPDATE (%s) ON catalog.contents TO %I', contents_columns, contents_columns, writer);

    -- 상세·인물·컬렉션·OTT 제공 상태: 넣고 고친다. OTT 이탈은 삭제가 아니라 is_available=false다.
    EXECUTE format(
        'GRANT SELECT, INSERT, UPDATE ON catalog.movie_details, catalog.tv_series_details, catalog.people, '
        || 'catalog.collections, catalog.content_ott_availability TO %I', writer);

    -- 작품별 연결표: 원천 기준으로 다시 맞출 수 있게 삭제도 허용한다.
    EXECUTE format(
        'GRANT SELECT, INSERT, UPDATE, DELETE ON catalog.content_genres, catalog.content_credits, catalog.content_countries, '
        || 'catalog.content_external_ids, catalog.content_alternative_titles TO %I', writer);

    -- 검색문서: 넣고 고친다. content_id는 trigger로 불변이다.
    EXECUTE format('GRANT SELECT, INSERT, UPDATE ON rag.content_search_documents TO %I', writer);

    -- 벡터: is_active는 전환 함수만 바꾼다.
    SELECT string_agg(quote_ident(column_name), ', ' ORDER BY ordinal_position) INTO embedding_columns
    FROM information_schema.columns
    WHERE table_schema = 'rag' AND table_name = 'content_embeddings' AND column_name <> 'is_active';
    EXECUTE format('GRANT SELECT ON rag.content_embeddings TO %I', writer);
    EXECUTE format('GRANT INSERT (%s), UPDATE (%s) ON rag.content_embeddings TO %I', embedding_columns, embedding_columns, writer);

    -- 적재 실행 기록.
    EXECUTE format('GRANT SELECT, INSERT, UPDATE ON ingest.ingestion_runs, ingest.ingestion_ott_observations TO %I', writer);

    EXECUTE format('GRANT USAGE ON ALL SEQUENCES IN SCHEMA rag, ingest TO %I', writer);

    EXECUTE format('GRANT EXECUTE ON FUNCTION rag.activate_embedding(BIGINT) TO %I', writer);
    EXECUTE format('GRANT EXECUTE ON FUNCTION catalog.refresh_content_searchability(UUID) TO %I', writer);
END $$;
