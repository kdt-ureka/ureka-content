-- 코드 리뷰 수정. V1은 체크섬을 유지한다.

-- contentTypeId는 API 필수 값이다. 선택지 없는 작품이나 부모 없는 장르는 조회 때 비지 않도록 적재 시점에 거부한다.
-- 기존 데이터가 어긋나 있으면 이 마이그레이션이 실패한다. 그때는 데이터를 고친 뒤 다시 적용한다.
ALTER TABLE catalog.contents
    ADD COLUMN content_type_kind TEXT GENERATED ALWAYS AS ('CONTENT_TYPE') STORED,
    ADD CONSTRAINT catalog_contents_content_type_fk FOREIGN KEY (content_type_kind, content_type)
        REFERENCES catalog.preference_options (kind, code) ON DELETE RESTRICT;

ALTER TABLE catalog.preference_options
    ADD COLUMN parent_required_kind TEXT GENERATED ALWAYS AS (CASE WHEN kind = 'GENRE' THEN 'CONTENT_TYPE' END) STORED,
    ADD CONSTRAINT catalog_preference_options_kind_id_key UNIQUE (kind, option_id),
    ADD CONSTRAINT catalog_preference_options_genre_parent_required CHECK (kind <> 'GENRE' OR parent_option_id IS NOT NULL),
    ADD CONSTRAINT catalog_preference_options_genre_parent_fk FOREIGN KEY (parent_required_kind, parent_option_id)
        REFERENCES catalog.preference_options (kind, option_id) ON DELETE RESTRICT;

-- ERD 2.20~2.22. 작품을 지워도 사용자 활동이 조용히 사라지지 않게 CASCADE를 RESTRICT로 되돌린다.
ALTER TABLE catalog.watch_activities RENAME COLUMN first_clicked_at TO first_watch_clicked_at;
ALTER TABLE catalog.watch_activities ADD COLUMN last_watch_clicked_at TIMESTAMPTZ;
UPDATE catalog.watch_activities SET last_watch_clicked_at = first_watch_clicked_at;
-- last_ott_id는 ERD에서 필수지만 V1 행은 어떤 OTT였는지 알 수 없어 NULL을 허용한다. 새 쓰기는 항상 채운다.
ALTER TABLE catalog.watch_activities
    ALTER COLUMN last_watch_clicked_at SET NOT NULL,
    ADD COLUMN last_ott_id UUID REFERENCES catalog.ott_providers (ott_id) ON DELETE RESTRICT,
    ADD CONSTRAINT catalog_watch_activities_click_order CHECK (last_watch_clicked_at >= first_watch_clicked_at),
    DROP CONSTRAINT watch_activities_content_id_fkey,
    ADD CONSTRAINT watch_activities_content_id_fkey FOREIGN KEY (content_id) REFERENCES catalog.contents (content_id) ON DELETE RESTRICT;
CREATE INDEX catalog_watch_activities_idx_1 ON catalog.watch_activities (content_id);

ALTER TABLE catalog.ignored_contents RENAME COLUMN ignored_at TO created_at;
ALTER TABLE catalog.ignored_contents
    ADD CONSTRAINT catalog_ignored_contents_expiry CHECK (expires_at > created_at),
    DROP CONSTRAINT ignored_contents_content_id_fkey,
    ADD CONSTRAINT ignored_contents_content_id_fkey FOREIGN KEY (content_id) REFERENCES catalog.contents (content_id) ON DELETE RESTRICT;
CREATE INDEX catalog_ignored_contents_idx_1 ON catalog.ignored_contents (expires_at);

ALTER TABLE catalog.recent_searches ADD CONSTRAINT catalog_recent_searches_query_not_blank CHECK (char_length(btrim(query)) > 0);

-- 시청처 클릭의 Idempotency-Key. 채팅과 같은 형태로 (주체, 라우트, 키)별 지문과 응답을 24시간 보관한다.
CREATE TABLE catalog.idempotency_keys (
    actor_id        UUID NOT NULL,
    route           TEXT NOT NULL,
    idempotency_key TEXT NOT NULL,
    fingerprint     TEXT NOT NULL,
    response        JSONB NOT NULL CHECK (jsonb_typeof(response) = 'object'),
    created_at      TIMESTAMPTZ NOT NULL,
    expires_at      TIMESTAMPTZ NOT NULL,
    PRIMARY KEY (actor_id, route, idempotency_key),
    CHECK (expires_at > created_at)
);
CREATE INDEX catalog_idempotency_keys_idx_1 ON catalog.idempotency_keys (expires_at);

-- 비회원 만료 시각. 회원은 NULL이고 스윕 대상이 아니다.
ALTER TABLE catalog.watch_activities ADD COLUMN actor_expires_at TIMESTAMPTZ;
CREATE INDEX catalog_watch_activities_idx_2 ON catalog.watch_activities (actor_expires_at) WHERE actor_expires_at IS NOT NULL;
