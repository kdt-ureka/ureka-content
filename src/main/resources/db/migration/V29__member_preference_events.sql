-- 회원별 클릭 취향 기록 (ureka-docs 회원별_클릭_취향_DB_계약, ureka-content #70)
-- 새 역할이나 GRANT는 없다. content 서비스의 접속 계정이 소유하고 읽고 쓴다.
CREATE TABLE catalog.member_preference_events (
    user_id UUID NOT NULL,
    event_id TEXT NOT NULL CHECK (char_length(event_id) BETWEEN 1 AND 128),
    content_id UUID NOT NULL REFERENCES catalog.contents (content_id) ON DELETE CASCADE,
    action TEXT NOT NULL CHECK (action IN ('DETAIL_VIEW', 'WATCH_CLICK', 'NOT_INTERESTED')),
    screen TEXT NOT NULL CHECK (screen IN ('HOME', 'SEARCH', 'CONTENT_DETAIL', 'RECOMMENDATION', 'DIRECT')),
    occurred_at TIMESTAMPTZ NOT NULL,
    created_at TIMESTAMPTZ NOT NULL DEFAULT now(),
    PRIMARY KEY (user_id, event_id)
);

CREATE UNIQUE INDEX member_preference_events_not_interested_idx
    ON catalog.member_preference_events (user_id, content_id) WHERE action = 'NOT_INTERESTED';
CREATE INDEX member_preference_events_user_occurred_idx
    ON catalog.member_preference_events (user_id, occurred_at DESC);
CREATE INDEX member_preference_events_content_idx
    ON catalog.member_preference_events (content_id);
