-- ERD v1.0에만 있고 현재 구조에는 없던 catalog 표를 더한다.
-- 기존 표(contents, content_genres, people, ott_providers, preference_options, recent_searches,
-- search_daily_counts, content_people, content_watch_providers)는 이번에 건드리지 않는다.
-- 기존 표를 ERD 구조로 바꾸는 작업과, 그때 걸 수 있는 외래키는 다음 마이그레이션에서 한다.
-- 정의는 ureka_ERD_v1.0_전체.zip의 06_구조DDL_SQL/01_content_db_schema.sql 그대로다.

-- 탈퇴·비회원 만료의 로컬 쓰기 차단 및 정리 확인
CREATE TABLE catalog.subject_cleanup_receipts (
    subject_id UUID NOT NULL,
    subject_kind TEXT NOT NULL,
    cleanup_request_id UUID NOT NULL,
    status TEXT DEFAULT 'BLOCKED' NOT NULL,
    blocked_at TIMESTAMPTZ DEFAULT CURRENT_TIMESTAMP NOT NULL,
    completed_at TIMESTAMPTZ,
    purge_after TIMESTAMPTZ,
    replay_safe_after TIMESTAMPTZ,
    PRIMARY KEY (subject_kind,subject_id),
    UNIQUE (cleanup_request_id),
    CHECK (subject_kind IN ('MEMBER','GUEST')),
    CHECK (status IN ('BLOCKED','COMPLETED')),
    CHECK ((status='COMPLETED') = (completed_at IS NOT NULL)),
    CHECK (completed_at IS NULL OR completed_at >= blocked_at),
    CHECK ((status='BLOCKED' AND purge_after IS NULL) OR (status='COMPLETED' AND (purge_after IS NULL OR (replay_safe_after IS NOT NULL AND purge_after >= completed_at AND purge_after >= replay_safe_after))))
);

COMMENT ON COLUMN catalog.subject_cleanup_receipts.subject_id IS 'MEMBER는 user_id, GUEST는 actor_id / 일반 ERD v0.0.18 계승';

COMMENT ON COLUMN catalog.subject_cleanup_receipts.subject_kind IS 'MEMBER / GUEST / 일반 ERD v0.0.18 계승';

COMMENT ON COLUMN catalog.subject_cleanup_receipts.cleanup_request_id IS '인증 발급 정리 요청 ID / 일반 ERD v0.0.18 계승';

COMMENT ON COLUMN catalog.subject_cleanup_receipts.status IS 'BLOCKED / COMPLETED / 일반 ERD v0.0.18 계승';

COMMENT ON COLUMN catalog.subject_cleanup_receipts.blocked_at IS '로컬 쓰기 금지 시각 / 일반 ERD v0.0.18 계승';

COMMENT ON COLUMN catalog.subject_cleanup_receipts.completed_at IS '로컬 정리 커밋 시각 / 일반 ERD v0.0.18 계승';

COMMENT ON COLUMN catalog.subject_cleanup_receipts.purge_after IS '안전 조건 확인 후 삭제 대상 시각. 미확인 시 NULL, 추가 유예일 없음 / 일반 ERD v0.0.18 계승';

COMMENT ON COLUMN catalog.subject_cleanup_receipts.replay_safe_after IS '기존 자격/진행작업/재시도의 유효 재생 상한. 근거 확인 없이 임의 시각 입력 금지 / 일반 ERD v0.0.18 계승';

-- 공통 작품과 외부 원천 식별자 연결
CREATE TABLE catalog.content_external_ids (
    content_id UUID NOT NULL,
    source TEXT NOT NULL,
    media_type TEXT NOT NULL,
    external_id BIGINT NOT NULL,
    PRIMARY KEY (content_id, source, media_type),
    UNIQUE (source, media_type, external_id),
    CHECK (char_length(btrim(source)) > 0),
    CHECK (media_type IN ('movie','tv')),
    CHECK (external_id > 0)
);

COMMENT ON COLUMN catalog.content_external_ids.content_id IS ' / AI 답변';

COMMENT ON COLUMN catalog.content_external_ids.source IS '초기 tmdb; 문자열 출처코드 / AI 답변';

COMMENT ON COLUMN catalog.content_external_ids.media_type IS 'movie/tv / AI 답변';

COMMENT ON COLUMN catalog.content_external_ids.external_id IS '유형 안에서의 TMDB 숫자키 / AI 답변';

-- 영화 시리즈·프랜차이즈 기준정보
CREATE TABLE catalog.collections (
    collection_id BIGINT NOT NULL,
    name TEXT NOT NULL,
    created_at TIMESTAMPTZ DEFAULT CURRENT_TIMESTAMP NOT NULL,
    updated_at TIMESTAMPTZ DEFAULT CURRENT_TIMESTAMP NOT NULL,
    PRIMARY KEY (collection_id),
    CHECK (collection_id > 0),
    CHECK (char_length(btrim(name)) > 0)
);

COMMENT ON COLUMN catalog.collections.collection_id IS ' / v2.1 계승';

COMMENT ON COLUMN catalog.collections.name IS ' / v2.1 계승';

COMMENT ON COLUMN catalog.collections.created_at IS '생성 시각 / v2.1 계승';

COMMENT ON COLUMN catalog.collections.updated_at IS '변경 시각; 앱 또는 갱신 trigger 의무 / v2.1 계승';

-- 영화 전용 상세
CREATE TABLE catalog.movie_details (
    content_id UUID NOT NULL,
    media_type TEXT DEFAULT 'movie' NOT NULL,
    runtime_minutes SMALLINT,
    release_date_kr DATE,
    certification_kr_raw TEXT,
    certification_kr_normalized TEXT,
    collection_id BIGINT,
    PRIMARY KEY (content_id),
    CHECK (media_type='movie'),
    CHECK (runtime_minutes IS NULL OR runtime_minutes > 0),
    CHECK (certification_kr_raw IS NULL OR char_length(btrim(certification_kr_raw)) > 0),
    CHECK (certification_kr_normalized IS NULL OR certification_kr_normalized IN ('ALL','12','15','19'))
);

COMMENT ON COLUMN catalog.movie_details.content_id IS ' / AI TV통합';

COMMENT ON COLUMN catalog.movie_details.media_type IS '부모유형 검사 전용 고정값; 업무입력 아님 / CN 상세화';

COMMENT ON COLUMN catalog.movie_details.runtime_minutes IS '원천0은NULL, 양수만 보존 / v2.1 계승';

COMMENT ON COLUMN catalog.movie_details.release_date_kr IS ' / v2.1 계승';

COMMENT ON COLUMN catalog.movie_details.certification_kr_raw IS ' / v2.1 계승';

COMMENT ON COLUMN catalog.movie_details.certification_kr_normalized IS 'ALL/12/15/19 또는미상NULL / v2.1 계승';

COMMENT ON COLUMN catalog.movie_details.collection_id IS ' / v2.1 계승';

-- TV 시리즈 전용 상세
CREATE TABLE catalog.tv_series_details (
    content_id UUID NOT NULL,
    media_type TEXT DEFAULT 'tv' NOT NULL,
    tv_type TEXT,
    number_of_seasons INTEGER,
    number_of_episodes INTEGER,
    certification_country TEXT,
    certification_raw TEXT,
    certification_normalized TEXT,
    PRIMARY KEY (content_id),
    CHECK (media_type='tv'),
    CHECK (tv_type IS NULL OR char_length(btrim(tv_type)) > 0),
    CHECK (number_of_seasons IS NULL OR number_of_seasons >= 0),
    CHECK (number_of_episodes IS NULL OR number_of_episodes >= 0),
    CHECK (certification_country IS NULL OR certification_country ~ '^[A-Z]{2}$'),
    CHECK (certification_raw IS NULL OR char_length(btrim(certification_raw)) > 0),
    CHECK (certification_normalized IS NULL OR certification_normalized IN ('ALL','12','15','19'))
);

COMMENT ON COLUMN catalog.tv_series_details.content_id IS ' / AI TV통합';

COMMENT ON COLUMN catalog.tv_series_details.media_type IS '부모유형 검사 전용 고정값 / CN 상세화';

COMMENT ON COLUMN catalog.tv_series_details.tv_type IS '원천TV 분류. 미정코드추측금지 / AI TV통합';

COMMENT ON COLUMN catalog.tv_series_details.number_of_seasons IS ' / AI TV통합';

COMMENT ON COLUMN catalog.tv_series_details.number_of_episodes IS ' / AI TV통합';

COMMENT ON COLUMN catalog.tv_series_details.certification_country IS 'TV 최종 CSV certification_country; 초기 KR / v0.0.20';

COMMENT ON COLUMN catalog.tv_series_details.certification_raw IS 'TV 최종 CSV certification_raw 원문 / v0.0.20';

COMMENT ON COLUMN catalog.tv_series_details.certification_normalized IS 'TV 최종 CSV certification 정규값 ALL/12/15/19 / v0.0.20';

-- TMDB 영화·TV 장르 기준정보
CREATE TABLE catalog.genres (
    genre_id INTEGER NOT NULL,
    name TEXT NOT NULL,
    PRIMARY KEY (genre_id),
    CHECK (genre_id > 0),
    CHECK (char_length(btrim(name)) > 0)
);

COMMENT ON COLUMN catalog.genres.genre_id IS ' / v2.1 계승';

COMMENT ON COLUMN catalog.genres.name IS ' / v2.1 계승';

-- 서비스 선택지와 TMDB 장르 N:M
CREATE TABLE catalog.preference_option_genres (
    option_id UUID NOT NULL,
    genre_id INTEGER NOT NULL,
    PRIMARY KEY (option_id, genre_id)
);

COMMENT ON COLUMN catalog.preference_option_genres.option_id IS ' / AI 답변';

COMMENT ON COLUMN catalog.preference_option_genres.genre_id IS ' / AI 답변';

-- 국가 기준정보
CREATE TABLE catalog.countries (
    country_code TEXT NOT NULL,
    name TEXT,
    PRIMARY KEY (country_code),
    CHECK (country_code ~ '^[A-Z]{2}$'),
    CHECK (name IS NULL OR char_length(btrim(name)) > 0)
);

COMMENT ON COLUMN catalog.countries.country_code IS ' / v2.1 계승';

COMMENT ON COLUMN catalog.countries.name IS ' / v2.1 계승';

-- 영화 제작국·TV 원산국 관계
CREATE TABLE catalog.content_countries (
    content_id UUID NOT NULL,
    country_code TEXT NOT NULL,
    PRIMARY KEY (content_id, country_code)
);

COMMENT ON COLUMN catalog.content_countries.content_id IS ' / AI TV통합';

COMMENT ON COLUMN catalog.content_countries.country_code IS ' / v2.1 계승';

-- 영화·TV 예고편과 부가 영상. CSV 배열/평탄 컬럼을 작품별 행으로 통합한다.
CREATE TABLE catalog.content_videos (
    content_video_id UUID NOT NULL,
    content_id UUID NOT NULL,
    source TEXT DEFAULT 'tmdb' NOT NULL,
    external_video_id TEXT,
    site TEXT NOT NULL,
    video_key TEXT NOT NULL,
    name TEXT NOT NULL,
    video_type TEXT NOT NULL,
    language_code TEXT,
    country_code TEXT,
    size_pixels SMALLINT,
    is_official BOOLEAN DEFAULT false NOT NULL,
    published_at TIMESTAMPTZ,
    source_url TEXT,
    PRIMARY KEY (content_video_id),
    UNIQUE (content_id, site, video_key),
    CHECK (char_length(btrim(source)) > 0),
    CHECK (external_video_id IS NULL OR char_length(btrim(external_video_id)) > 0),
    CHECK (char_length(btrim(site)) > 0),
    CHECK (char_length(btrim(video_key)) > 0),
    CHECK (char_length(btrim(name)) > 0),
    CHECK (char_length(btrim(video_type)) > 0),
    CHECK (language_code IS NULL OR language_code ~ '^[a-z]{2}$'),
    CHECK (country_code IS NULL OR country_code ~ '^[A-Z]{2}$'),
    CHECK (size_pixels IS NULL OR size_pixels > 0),
    CHECK (source_url IS NULL OR source_url ~ '^https://[^[:space:]]+$')
);

COMMENT ON TABLE catalog.content_videos IS 'movie videos[]와 TV video_*를 정규화한 작품별 영상 / v0.0.20';

-- 영화·TV 대체 제목
CREATE TABLE catalog.content_alternative_titles (
    content_id UUID NOT NULL,
    country_code TEXT NOT NULL,
    title TEXT NOT NULL,
    title_type TEXT DEFAULT '' NOT NULL,
    PRIMARY KEY (content_id, country_code, title, title_type),
    CHECK (char_length(btrim(title)) > 0)
);

COMMENT ON COLUMN catalog.content_alternative_titles.content_id IS ' / AI TV통합';

COMMENT ON COLUMN catalog.content_alternative_titles.country_code IS ' / v2.1 계승';

COMMENT ON COLUMN catalog.content_alternative_titles.title IS ' / v2.1 계승';

COMMENT ON COLUMN catalog.content_alternative_titles.title_type IS '원천미제공시빈문자열허용 / v2.1 계승';

ALTER TABLE catalog.movie_details ADD FOREIGN KEY (collection_id) REFERENCES catalog.collections(collection_id) ON DELETE SET NULL;

ALTER TABLE catalog.preference_option_genres ADD FOREIGN KEY (genre_id) REFERENCES catalog.genres(genre_id) ON DELETE RESTRICT;

ALTER TABLE catalog.content_countries ADD FOREIGN KEY (country_code) REFERENCES catalog.countries(country_code) ON DELETE RESTRICT;

ALTER TABLE catalog.content_alternative_titles ADD FOREIGN KEY (country_code) REFERENCES catalog.countries(country_code) ON DELETE RESTRICT;

CREATE INDEX catalog_option_genres_reverse_idx ON catalog.preference_option_genres (genre_id, option_id);

CREATE INDEX catalog_content_countries_reverse_idx ON catalog.content_countries (country_code, content_id);

CREATE INDEX catalog_content_videos_content_idx ON catalog.content_videos (content_id, video_type, is_official, published_at DESC);

-- updated_at 자동 갱신 함수. ERD DDL 그대로이며 아래 트리거들이 쓴다.
CREATE FUNCTION catalog.touch_updated_at() RETURNS trigger LANGUAGE plpgsql AS $$
BEGIN NEW.updated_at := CURRENT_TIMESTAMP; RETURN NEW; END;
$$;

CREATE TRIGGER touch_updated_at BEFORE UPDATE ON catalog.collections FOR EACH ROW EXECUTE FUNCTION catalog.touch_updated_at();

ALTER TABLE catalog.preference_option_genres ADD FOREIGN KEY (option_id) REFERENCES catalog.preference_options(option_id) ON DELETE CASCADE;
