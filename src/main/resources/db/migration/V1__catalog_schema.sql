-- ERD v0.0.17 catalog 스키마. 작품 데이터 출처가 정해지지 않아 상세 정보를 contents에 함께 둔다(PROGRESS.md 참고).
CREATE EXTENSION IF NOT EXISTS pg_trgm SCHEMA public;

CREATE TABLE catalog.ott_providers (
    ott_id    UUID PRIMARY KEY,
    code      TEXT NOT NULL UNIQUE,
    name      TEXT NOT NULL,
    is_active BOOLEAN NOT NULL DEFAULT true
);

CREATE TABLE catalog.preference_options (
    option_id        UUID PRIMARY KEY,
    kind             TEXT NOT NULL CHECK (kind IN ('CONTENT_TYPE', 'GENRE', 'ERA', 'SITUATION', 'MOOD', 'CATEGORY', 'SUBCATEGORY')),
    code             TEXT NOT NULL,
    label            TEXT NOT NULL,
    parent_option_id UUID REFERENCES catalog.preference_options (option_id) ON DELETE RESTRICT,
    sort_order       INTEGER NOT NULL DEFAULT 0,
    is_active        BOOLEAN NOT NULL DEFAULT true,
    UNIQUE (kind, code),
    CHECK (parent_option_id IS NULL OR parent_option_id <> option_id)
);
CREATE INDEX catalog_preference_options_idx_1 ON catalog.preference_options (parent_option_id, sort_order);

CREATE TABLE catalog.contents (
    content_id       UUID PRIMARY KEY,
    catalog_source   TEXT NOT NULL,
    content_type     TEXT NOT NULL,
    external_work_id TEXT NOT NULL CHECK (char_length(external_work_id) > 0),
    title            TEXT NOT NULL,
    description      TEXT,
    runtime_minutes  INTEGER CHECK (runtime_minutes >= 0),
    poster_url       TEXT,
    release_year     INTEGER,
    created_at       TIMESTAMPTZ NOT NULL DEFAULT CURRENT_TIMESTAMP,
    UNIQUE (catalog_source, content_type, external_work_id)
);
CREATE INDEX catalog_contents_title_trgm_idx ON catalog.contents USING gin (title public.gin_trgm_ops);

CREATE TABLE catalog.content_genres (
    content_id UUID NOT NULL REFERENCES catalog.contents (content_id) ON DELETE CASCADE,
    genre_id   UUID NOT NULL REFERENCES catalog.preference_options (option_id) ON DELETE RESTRICT,
    PRIMARY KEY (content_id, genre_id)
);

CREATE TABLE catalog.people (
    person_id UUID PRIMARY KEY,
    name      TEXT NOT NULL
);
CREATE INDEX catalog_people_name_trgm_idx ON catalog.people USING gin (name public.gin_trgm_ops);

CREATE TABLE catalog.content_people (
    content_id UUID NOT NULL REFERENCES catalog.contents (content_id) ON DELETE CASCADE,
    person_id  UUID NOT NULL REFERENCES catalog.people (person_id) ON DELETE CASCADE,
    role       TEXT NOT NULL CHECK (role IN ('ACTOR', 'DIRECTOR')),
    sort_order INTEGER NOT NULL DEFAULT 0,
    PRIMARY KEY (content_id, person_id, role)
);
CREATE INDEX catalog_content_people_idx_1 ON catalog.content_people (person_id, role);

CREATE TABLE catalog.content_watch_providers (
    content_id UUID NOT NULL REFERENCES catalog.contents (content_id) ON DELETE CASCADE,
    ott_id     UUID NOT NULL REFERENCES catalog.ott_providers (ott_id) ON DELETE RESTRICT,
    target_url TEXT NOT NULL,
    available  BOOLEAN NOT NULL,
    checked_at TIMESTAMPTZ NOT NULL DEFAULT CURRENT_TIMESTAMP,
    PRIMARY KEY (content_id, ott_id)
);

-- ERD의 app 소유 테이블 중 작품 서비스 경계에 속하는 활동 기록
CREATE TABLE catalog.watch_activities (
    actor_id         UUID NOT NULL,
    content_id       UUID NOT NULL REFERENCES catalog.contents (content_id) ON DELETE CASCADE,
    first_clicked_at TIMESTAMPTZ NOT NULL,
    PRIMARY KEY (actor_id, content_id)
);

CREATE TABLE catalog.ignored_contents (
    user_id    UUID NOT NULL,
    content_id UUID NOT NULL REFERENCES catalog.contents (content_id) ON DELETE CASCADE,
    ignored_at TIMESTAMPTZ NOT NULL,
    expires_at TIMESTAMPTZ NOT NULL,
    PRIMARY KEY (user_id, content_id)
);

CREATE TABLE catalog.recent_searches (
    recent_search_id UUID PRIMARY KEY,
    user_id          UUID NOT NULL,
    query            TEXT NOT NULL,
    searched_at      TIMESTAMPTZ NOT NULL,
    UNIQUE (user_id, query)
);
