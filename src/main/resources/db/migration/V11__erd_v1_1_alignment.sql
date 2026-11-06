-- ERD v1.1 정합 (ureka-docs db/erd-v1.1/15_v1.0_to_v1.1_migration.sql의 content_db 부분).
-- 1) 대표 영상을 catalog.contents.video_* 8개 nullable 컬럼으로 둔다. 콘텐츠당 최대 1개.
-- 2) 기존 catalog.content_videos에서 대표 1개를 백필한 뒤 표를 지운다.
-- 3) rag.content_search_documents의 합성 문자열(embedding_text, document_input)은 저장하지 않는다.
-- 이 레포의 코드는 content_videos와 두 컬럼을 참조하지 않는다(뷰·함수 참조도 없음).

ALTER TABLE catalog.contents
    ADD COLUMN video_key TEXT,
    ADD COLUMN video_name TEXT,
    ADD COLUMN video_type TEXT,
    ADD COLUMN video_site TEXT,
    ADD COLUMN video_official BOOLEAN,
    ADD COLUMN video_language TEXT,
    ADD COLUMN video_published_at TIMESTAMPTZ,
    ADD COLUMN video_url TEXT,
    ADD CONSTRAINT contents_video_key_nonblank CHECK (video_key IS NULL OR char_length(btrim(video_key)) > 0),
    ADD CONSTRAINT contents_video_name_nonblank CHECK (video_name IS NULL OR char_length(btrim(video_name)) > 0),
    ADD CONSTRAINT contents_video_type_allowed CHECK (video_type IS NULL OR video_type IN ('Trailer', 'Teaser', 'Clip')),
    ADD CONSTRAINT contents_video_site_nonblank CHECK (video_site IS NULL OR char_length(btrim(video_site)) > 0),
    ADD CONSTRAINT contents_video_language_format CHECK (video_language IS NULL OR video_language ~ '^[a-z]{2}$'),
    ADD CONSTRAINT contents_video_url_https CHECK (video_url IS NULL OR video_url ~ '^https://[^[:space:]]+$'),
    ADD CONSTRAINT contents_video_all_or_none CHECK (
        (video_key IS NULL AND video_name IS NULL AND video_type IS NULL AND video_site IS NULL
            AND video_official IS NULL AND video_language IS NULL AND video_published_at IS NULL AND video_url IS NULL)
        OR
        (video_key IS NOT NULL AND video_name IS NOT NULL AND video_type IS NOT NULL AND video_site IS NOT NULL
            AND video_official IS NOT NULL AND video_language IS NOT NULL AND video_published_at IS NOT NULL AND video_url IS NOT NULL)
    );

COMMENT ON COLUMN catalog.contents.video_key IS '대표 영상 외부 키; 콘텐츠당 최대 1개 / v0.0.21';
COMMENT ON COLUMN catalog.contents.video_name IS '대표 영상 이름 / v0.0.21';
COMMENT ON COLUMN catalog.contents.video_type IS 'Trailer 우선, 없으면 Teaser, 없으면 Clip; 모두 없으면 NULL / v0.0.21';
COMMENT ON COLUMN catalog.contents.video_site IS '대표 영상 사이트 / v0.0.21';
COMMENT ON COLUMN catalog.contents.video_official IS '대표 영상 공식 여부 / v0.0.21';
COMMENT ON COLUMN catalog.contents.video_language IS '대표 영상 언어코드 / v0.0.21';
COMMENT ON COLUMN catalog.contents.video_published_at IS '대표 영상 게시 시각 / v0.0.21';
COMMENT ON COLUMN catalog.contents.video_url IS '대표 영상 URL / v0.0.21';

-- 백필. v1.1 CHECK를 모두 만족하는 영상만 후보로 삼는다.
-- content_videos는 언어·게시 시각·URL이 nullable이고 유형이 자유 문자열이었다. 8개 중 하나라도 비거나
-- 형식이 맞지 않으면 "부분 데이터 금지"에 걸리므로 후보에서 뺀다. URL을 site/key로 지어내지 않는다.
-- 우선순위: Trailer → Teaser → Clip. 같은 유형 안에서는 공식 영상, 최근 게시, video_key, content_video_id 순.
WITH candidates AS (
    SELECT v.content_id,
           v.video_key,
           v.name,
           v.video_type,
           v.site,
           v.is_official,
           v.language_code,
           v.published_at,
           v.source_url,
           row_number() OVER (
               PARTITION BY v.content_id
               ORDER BY CASE v.video_type WHEN 'Trailer' THEN 1 WHEN 'Teaser' THEN 2 ELSE 3 END,
                        v.is_official DESC,
                        v.published_at DESC,
                        v.video_key,
                        v.content_video_id
           ) AS pick
    FROM catalog.content_videos v
    WHERE v.video_type IN ('Trailer', 'Teaser', 'Clip')
      AND v.language_code ~ '^[a-z]{2}$'
      AND v.published_at IS NOT NULL
      AND v.source_url ~ '^https://[^[:space:]]+$'
)
UPDATE catalog.contents c
SET video_key = s.video_key,
    video_name = s.name,
    video_type = s.video_type,
    video_site = s.site,
    video_official = s.is_official,
    video_language = s.language_code,
    video_published_at = s.published_at,
    video_url = s.source_url
FROM candidates s
WHERE s.pick = 1
  AND s.content_id = c.content_id;

ALTER TABLE rag.content_search_documents
    DROP COLUMN embedding_text,
    DROP COLUMN document_input;

-- 인덱스와 FK는 표와 함께 지워진다.
DROP TABLE catalog.content_videos;
