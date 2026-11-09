-- catalog.content_genres를 ERD v1.1 구조로 바꾼다(ureka-docs db/erd-v1.1/01_ERD_최종설계.md
-- catalog.content_genres, 06_구조DDL_SQL/01_content_db_schema.sql).
-- 지금 있는 content_genres(genre_id UUID → preference_options)는 V1 당시의 임시 구조다.
--
-- Codex 검토(2026-11-09): DROP이 기존 장르 연결을 그냥 버리면 안 된다. 그래서 DROP 전에
-- preference_option_genres로 옵션 UUID → TMDB 정수로 번역해 백필하고, 번역표에 없어 백필하지
-- 못한 행 수는 RAISE NOTICE로 남긴다. 번역 가능한 행이 전혀 없어도(지금 로컬 데이터는 실제로
-- 이 경우다) 절차 자체는 항상 같다.
--
-- catalog.genres(TMDB 정수 장르 코드) 기준 데이터는 이 레포(Flyway)가 소유한다. ingest는 작품에
-- 장르를 매길 때 이 표를 참조만 하고, 기준 데이터 자체는 넣지 않는다.
--
-- catalog.preference_option_genres(화면 장르 선택지 ↔ TMDB 장르) 매핑값은 지금 4개 옵션에 대한
-- 임시값이다. recommend의 매핑 파일(화면 장르 UUID → TMDB 장르)과 반드시 같아야 하므로 박준우 확인 필요.

-- 1) 기준 데이터: 백필·FK가 필요하므로 DROP보다 먼저 심는다 -------------------------------

-- TMDB 공개 장르 목록(movie+tv). 작품 데이터가 아니라 화면/검색이 함께 쓰는 기준 데이터다.
INSERT INTO catalog.genres (genre_id, name) VALUES
 (28, 'Action'),
 (12, 'Adventure'),
 (16, 'Animation'),
 (35, 'Comedy'),
 (80, 'Crime'),
 (99, 'Documentary'),
 (18, 'Drama'),
 (10751, 'Family'),
 (14, 'Fantasy'),
 (36, 'History'),
 (27, 'Horror'),
 (10402, 'Music'),
 (9648, 'Mystery'),
 (10749, 'Romance'),
 (878, 'Science Fiction'),
 (10770, 'TV Movie'),
 (53, 'Thriller'),
 (10752, 'War'),
 (37, 'Western'),
 (10759, 'Action & Adventure'),
 (10762, 'Kids'),
 (10763, 'News'),
 (10764, 'Reality'),
 (10765, 'Sci-Fi & Fantasy'),
 (10766, 'Soap'),
 (10767, 'Talk'),
 (10768, 'War & Politics')
ON CONFLICT DO NOTHING;

-- 화면 GENRE 선택지(V4) ↔ TMDB 장르. 박준우 확인 전까지 임시값이고, 아래 백필이 이 표를 쓴다.
-- 가족(ANIMATION_FAMILY)은 10751(Family)만 매핑한다. 16(Animation)은 별도 분류라 넣지 않는다.
INSERT INTO catalog.preference_option_genres (option_id, genre_id) VALUES
 ('00000000-0000-7000-8000-000000000111', 18),    -- 드라마 → Drama
 ('00000000-0000-7000-8000-000000000112', 53),    -- 스릴러 → Thriller
 ('00000000-0000-7000-8000-000000000115', 80),    -- 범죄 → Crime
 ('00000000-0000-7000-8000-000000000116', 10751)  -- 가족 → Family
ON CONFLICT DO NOTHING;

-- 2) 백필: 기존 옵션 UUID 연결을 TMDB 정수로 번역해 임시로 담아 둔다 --------------------------
-- DROP 뒤에는 원본 content_genres가 없어 번역할 수 없다. 먼저 번역해 session-local temp
-- 표에 옮긴다. 한 작품이 같은 TMDB 장르로 중복 번역될 수 있어 DISTINCT로 정리한다.

CREATE TEMP TABLE content_genres_backfill AS
SELECT DISTINCT cg.content_id, pog.genre_id
FROM catalog.content_genres cg
JOIN catalog.preference_option_genres pog ON pog.option_id = cg.genre_id;

DO $$
DECLARE
    unmapped_count BIGINT;
BEGIN
    SELECT count(*) INTO unmapped_count
    FROM (
        SELECT DISTINCT cg.content_id, cg.genre_id
        FROM catalog.content_genres cg
        WHERE NOT EXISTS (SELECT 1 FROM catalog.preference_option_genres pog WHERE pog.option_id = cg.genre_id)
    ) orphaned;
    IF unmapped_count > 0 THEN
        RAISE NOTICE '옵션→TMDB 매핑이 없어 백필하지 못한 content_genres 행 %건. preference_option_genres 매핑을 보완한 뒤 수동으로 넣어야 한다.', unmapped_count;
    END IF;
END $$;

-- 3) DROP/CREATE로 ERD 구조로 바꾼다 ------------------------------------------------------
-- 지금 들어있던 행은 위에서 백필했거나(매핑 있음) RAISE NOTICE로 남겼다(매핑 없음).

DROP TABLE catalog.content_genres;

CREATE TABLE catalog.content_genres (
    content_id UUID NOT NULL REFERENCES catalog.contents (content_id) ON DELETE CASCADE,
    genre_id INTEGER NOT NULL REFERENCES catalog.genres (genre_id) ON DELETE RESTRICT,
    PRIMARY KEY (content_id, genre_id)
);

COMMENT ON COLUMN catalog.content_genres.content_id IS ' / AI TV통합';

COMMENT ON COLUMN catalog.content_genres.genre_id IS ' / v2.1 계승';

CREATE INDEX catalog_content_genres_reverse_idx ON catalog.content_genres (genre_id, content_id);

-- DROP/CREATE로 표 객체가 바뀌면서 V12가 content_genres에 준 적재 전용 권한도 함께 사라졌다.
-- 같은 권한(SELECT, INSERT, UPDATE, DELETE)을 같은 역할 이름 규칙(V12와 동일)으로 되살린다.
DO $$
DECLARE
    writer TEXT := current_database() || '_ingest_writer';
BEGIN
    EXECUTE format('GRANT SELECT, INSERT, UPDATE, DELETE ON catalog.content_genres TO %I', writer);
END $$;

-- 4) 백필 데이터를 새 표에 넣는다 ----------------------------------------------------------

INSERT INTO catalog.content_genres (content_id, genre_id)
SELECT content_id, genre_id FROM content_genres_backfill
ON CONFLICT DO NOTHING;

DROP TABLE content_genres_backfill;
