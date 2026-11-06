-- 작품 원장을 ERD v1.0 구조로 옮긴다.
-- CONTENT_TYPE 선택지와 media_type의 대응은 미결정이라 content_type, content_type_kind, release_year는 남겨 둔다.
-- 이 세 열은 지금 API 응답(contentTypeId, releaseYear)이 쓰고 있고, 대응이 정해지면 그때 지운다.

-- 지금 들어 있는 작품이 영화가 아니면 대응을 사람이 정해야 하므로 멈춘다.
DO $$
DECLARE other TEXT;
BEGIN
    SELECT string_agg(DISTINCT content_type, ', ') INTO other FROM catalog.contents WHERE lower(content_type) <> 'movie';
    IF other IS NOT NULL THEN
        RAISE EXCEPTION '콘텐츠 유형(%)과 ERD media_type(movie/tv)의 대응이 정해지지 않았습니다. 대응을 정한 뒤 다시 실행하세요.', other;
    END IF;
END $$;

ALTER TABLE catalog.contents
    ADD COLUMN media_type           TEXT,
    ADD COLUMN overview             TEXT,
    ADD COLUMN tagline              TEXT,
    ADD COLUMN content_group        TEXT,
    ADD COLUMN initial_release_date DATE,
    ADD COLUMN original_language    TEXT,
    ADD COLUMN status               TEXT,
    ADD COLUMN vote_average         NUMERIC(5,3) DEFAULT 0 NOT NULL,
    ADD COLUMN vote_count           INTEGER DEFAULT 0 NOT NULL,
    ADD COLUMN popularity           DOUBLE PRECISION DEFAULT 0 NOT NULL,
    ADD COLUMN poster_path          TEXT,
    ADD COLUMN backdrop_path        TEXT,
    ADD COLUMN is_adult             BOOLEAN DEFAULT false NOT NULL,
    ADD COLUMN is_searchable        BOOLEAN DEFAULT false NOT NULL,
    ADD COLUMN search_excluded_at   TIMESTAMPTZ DEFAULT CURRENT_TIMESTAMP,
    ADD COLUMN manual_hidden        BOOLEAN DEFAULT false NOT NULL,
    ADD COLUMN policy_excluded      BOOLEAN DEFAULT false NOT NULL,
    ADD COLUMN fetched_at_utc       TIMESTAMPTZ,
    ADD COLUMN updated_at           TIMESTAMPTZ DEFAULT CURRENT_TIMESTAMP NOT NULL;

-- 지금 있는 작품은 모두 검색에 걸리고 있으므로 그대로 검색 대상으로 둔다.
-- ERD는 빈 overview와 빈 original_title을 허용하지 않아, 없으면 제목을 쓴다.
-- 수집 시각은 알 수 없어 옮긴 시각으로 둔다. 백필이 실제 값으로 덮어쓴다.
UPDATE catalog.contents SET
    media_type           = 'movie',
    overview             = coalesce(nullif(btrim(description), ''), title),
    original_title       = coalesce(nullif(btrim(original_title), ''), title),
    poster_path          = poster_url,
    initial_release_date = make_date(release_year, 1, 1),
    fetched_at_utc       = CURRENT_TIMESTAMP,
    is_searchable        = true,
    search_excluded_at   = NULL;

-- 외부 ID는 숫자만 옮긴다. 로컬·테스트용 문자열 ID는 대응되는 TMDB 번호가 없어 버린다.
INSERT INTO catalog.content_external_ids (content_id, source, media_type, external_id)
SELECT content_id, catalog_source, media_type, external_work_id::BIGINT
FROM catalog.contents
WHERE external_work_id ~ '^[1-9][0-9]*$'
ON CONFLICT DO NOTHING;

-- 상영시간과 관람등급은 영화 상세로 옮긴다. 등급은 ERD가 정한 네 값만 정규화 열에 넣는다.
INSERT INTO catalog.movie_details (content_id, media_type, runtime_minutes, certification_kr_raw, certification_kr_normalized)
SELECT content_id, 'movie', nullif(runtime_minutes, 0), nullif(btrim(certification), ''),
       CASE WHEN btrim(certification) IN ('ALL', '12', '15', '19') THEN btrim(certification) END
FROM catalog.contents
WHERE media_type = 'movie'
ON CONFLICT DO NOTHING;

-- 열을 지우면 그 열을 쓰던 제약도 함께 사라진다.
ALTER TABLE catalog.contents
    DROP COLUMN catalog_source,
    DROP COLUMN external_work_id,
    DROP COLUMN description,
    DROP COLUMN poster_url,
    DROP COLUMN runtime_minutes,
    DROP COLUMN certification;

ALTER TABLE catalog.contents
    ALTER COLUMN media_type SET NOT NULL,
    ALTER COLUMN overview SET NOT NULL,
    ALTER COLUMN original_title SET NOT NULL,
    ALTER COLUMN fetched_at_utc SET NOT NULL,
    ADD CONSTRAINT contents_content_id_media_type_key UNIQUE (content_id, media_type),
    ADD CONSTRAINT contents_media_type_values CHECK (media_type IN ('movie', 'tv')),
    ADD CONSTRAINT contents_title_not_blank CHECK (char_length(btrim(title)) > 0),
    ADD CONSTRAINT contents_original_title_not_blank CHECK (char_length(btrim(original_title)) > 0),
    ADD CONSTRAINT contents_overview_not_blank CHECK (char_length(btrim(overview)) > 0),
    ADD CONSTRAINT contents_tagline_not_blank CHECK (tagline IS NULL OR char_length(btrim(tagline)) > 0),
    ADD CONSTRAINT contents_content_group_not_blank CHECK (content_group IS NULL OR char_length(btrim(content_group)) > 0),
    ADD CONSTRAINT contents_poster_path_not_blank CHECK (poster_path IS NULL OR char_length(btrim(poster_path)) > 0),
    ADD CONSTRAINT contents_backdrop_path_not_blank CHECK (backdrop_path IS NULL OR char_length(btrim(backdrop_path)) > 0),
    ADD CONSTRAINT contents_status_not_blank CHECK (status IS NULL OR char_length(btrim(status)) > 0),
    ADD CONSTRAINT contents_original_language_format CHECK (original_language IS NULL OR original_language ~ '^[a-z]{2}$'),
    ADD CONSTRAINT contents_vote_average_range CHECK (vote_average BETWEEN 0 AND 10),
    ADD CONSTRAINT contents_vote_count_positive CHECK (vote_count >= 0),
    ADD CONSTRAINT contents_popularity_finite CHECK (popularity >= 0 AND popularity < 'Infinity'::DOUBLE PRECISION),
    ADD CONSTRAINT contents_search_flags CHECK (
        (is_searchable AND search_excluded_at IS NULL AND NOT manual_hidden AND NOT policy_excluded)
        OR (NOT is_searchable AND search_excluded_at IS NOT NULL)
    );

CREATE INDEX catalog_contents_media_date_idx ON catalog.contents (media_type, initial_release_date) WHERE is_searchable;
CREATE INDEX catalog_contents_searchable_idx ON catalog.contents (content_id) WHERE is_searchable;

-- V5에서 원장 구조가 아직 ERD와 달라 미뤄 둔 외래키를 지금 건다.
ALTER TABLE catalog.content_external_ids
    ADD FOREIGN KEY (content_id, media_type) REFERENCES catalog.contents (content_id, media_type) ON DELETE RESTRICT;
ALTER TABLE catalog.movie_details
    ADD FOREIGN KEY (content_id, media_type) REFERENCES catalog.contents (content_id, media_type) ON DELETE CASCADE;
ALTER TABLE catalog.tv_series_details
    ADD FOREIGN KEY (content_id, media_type) REFERENCES catalog.contents (content_id, media_type) ON DELETE CASCADE;
ALTER TABLE catalog.content_countries
    ADD FOREIGN KEY (content_id) REFERENCES catalog.contents (content_id) ON DELETE CASCADE;
ALTER TABLE catalog.content_videos
    ADD FOREIGN KEY (content_id) REFERENCES catalog.contents (content_id) ON DELETE CASCADE;
ALTER TABLE catalog.content_alternative_titles
    ADD FOREIGN KEY (content_id) REFERENCES catalog.contents (content_id) ON DELETE CASCADE;
ALTER TABLE rag.content_search_documents
    ADD FOREIGN KEY (content_id) REFERENCES catalog.contents (content_id) ON DELETE CASCADE;
ALTER TABLE ingest.ingestion_ott_observations
    ADD FOREIGN KEY (content_id) REFERENCES catalog.contents (content_id) ON DELETE RESTRICT;
