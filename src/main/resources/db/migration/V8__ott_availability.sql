-- OTT 제공자와 작품별 제공 상태를 ERD v1.0 구조로 옮긴다.
-- ott_provider_id 값은 그대로 두고 열 이름만 바꾼다. code는 ERD가 소문자만 허용해서 내려 쓴다.
-- code는 API 응답 계약에 없는 내부 값이라 값 변경의 영향이 서비스 밖으로 나가지 않는다.

ALTER TABLE catalog.ott_providers RENAME COLUMN ott_id TO ott_provider_id;

-- 대문자와 소문자가 같이 있으면 내려 쓸 때 code가 겹친다. 어느 행을 남길지는 사람이 정해야 하므로 멈춘다.
DO $$
DECLARE conflicting TEXT;
BEGIN
    SELECT string_agg(DISTINCT lower(code), ', ') INTO conflicting
    FROM catalog.ott_providers
    GROUP BY lower(code) HAVING count(*) > 1;
    IF conflicting IS NOT NULL THEN
        RAISE EXCEPTION 'OTT 제공자 code가 대소문자만 다른 중복입니다(%). 한쪽을 지우거나 code를 고친 뒤 다시 실행하세요.', conflicting;
    END IF;
END $$;

UPDATE catalog.ott_providers SET code = lower(code);

ALTER TABLE catalog.ott_providers
    ADD COLUMN tmdb_provider_id INTEGER,
    ADD COLUMN home_url TEXT,
    ADD COLUMN created_at TIMESTAMPTZ DEFAULT CURRENT_TIMESTAMP NOT NULL,
    ADD COLUMN updated_at TIMESTAMPTZ DEFAULT CURRENT_TIMESTAMP NOT NULL,
    ADD CONSTRAINT ott_providers_tmdb_provider_id_key UNIQUE (tmdb_provider_id),
    ADD CONSTRAINT ott_providers_code_format CHECK (code ~ '^[a-z][a-z0-9_]*$'),
    ADD CONSTRAINT ott_providers_name_not_blank CHECK (char_length(btrim(name)) > 0),
    ADD CONSTRAINT ott_providers_tmdb_positive CHECK (tmdb_provider_id IS NULL OR tmdb_provider_id > 0),
    ADD CONSTRAINT ott_providers_home_url_https CHECK (home_url IS NULL OR home_url ~ '^https://[^[:space:]]+$');

-- 키가 (지역, 제공 형태)까지 늘어나고 관측 시각이 필수라서 새로 만들고 옮긴다.
CREATE TABLE catalog.content_ott_availability (
    content_id         UUID NOT NULL REFERENCES catalog.contents (content_id) ON DELETE CASCADE,
    ott_provider_id    UUID NOT NULL REFERENCES catalog.ott_providers (ott_provider_id) ON DELETE RESTRICT,
    region             TEXT DEFAULT 'KR' NOT NULL,
    offer_type         TEXT DEFAULT 'flatrate' NOT NULL,
    is_available       BOOLEAN DEFAULT true NOT NULL,
    external_url       TEXT,
    url_checked_at     TIMESTAMPTZ,
    consecutive_misses SMALLINT DEFAULT 0 NOT NULL,
    first_seen_at      TIMESTAMPTZ NOT NULL,
    last_seen_at       TIMESTAMPTZ NOT NULL,
    last_changed_at    TIMESTAMPTZ NOT NULL,
    last_seen_run_id   BIGINT REFERENCES ingest.ingestion_runs (run_id) ON DELETE RESTRICT,
    last_missed_run_id BIGINT REFERENCES ingest.ingestion_runs (run_id) ON DELETE RESTRICT,
    PRIMARY KEY (content_id, ott_provider_id, region, offer_type),
    CHECK (region ~ '^[A-Z]{2}$'),
    CHECK (char_length(btrim(offer_type)) > 0),
    CHECK (consecutive_misses >= 0),
    CHECK (last_seen_at >= first_seen_at),
    CHECK (last_changed_at >= first_seen_at),
    CHECK (external_url IS NULL OR external_url ~ '^https://[^[:space:]]+$')
);

-- 옛 행은 지역 KR, 정액(flatrate) 관측으로 옮긴다. 관측 시각은 알 수 없어 옮긴 시각으로 둔다.
-- https가 아닌 주소는 ERD 제약을 못 넘기므로 비운다. 백필이 다시 채운다.
INSERT INTO catalog.content_ott_availability
    (content_id, ott_provider_id, region, offer_type, is_available, external_url, url_checked_at, first_seen_at, last_seen_at, last_changed_at)
SELECT content_id, ott_id, 'KR', 'flatrate', available,
       CASE WHEN target_url ~ '^https://[^[:space:]]+$' THEN target_url END,
       checked_at, CURRENT_TIMESTAMP, CURRENT_TIMESTAMP, CURRENT_TIMESTAMP
FROM catalog.content_watch_providers;

DROP TABLE catalog.content_watch_providers;

CREATE INDEX catalog_availability_provider_idx
    ON catalog.content_ott_availability (ott_provider_id, region, offer_type, content_id) WHERE is_available;

ALTER TABLE ingest.ingestion_ott_observations
    ADD FOREIGN KEY (ott_provider_id) REFERENCES catalog.ott_providers (ott_provider_id) ON DELETE RESTRICT;
