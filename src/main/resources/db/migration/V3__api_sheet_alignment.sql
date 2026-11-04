-- API 명세 v2 정렬. V1, V2는 체크섬을 유지한다.

ALTER TABLE catalog.preference_options ADD COLUMN is_available BOOLEAN NOT NULL DEFAULT true;

ALTER TABLE catalog.contents
    ADD COLUMN original_title TEXT,
    ADD COLUMN certification  TEXT;

CREATE TABLE catalog.search_daily_counts (
    search_date DATE   NOT NULL,
    query       TEXT   NOT NULL,
    count       BIGINT NOT NULL,
    PRIMARY KEY (search_date, query)
);
CREATE INDEX catalog_search_daily_counts_idx_1 ON catalog.search_daily_counts (search_date, count DESC);

-- 보러 가기와 관심 없음은 채팅 서비스(app 스키마)로 옮겼다. 이 표의 행은 옮기지 않고 함께 지운다.
DROP TABLE catalog.watch_activities;
DROP TABLE catalog.ignored_contents;
DROP TABLE catalog.idempotency_keys;
