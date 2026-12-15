-- 상세 보기 기록의 화면 값에 발견·아티클·숏츠를 더한다 (ureka-docs #215, 회원별_클릭_취향_DB_계약)
-- 기존 값 5개는 그대로 받으므로 쌓인 줄은 바뀌지 않는다. 새 역할이나 GRANT는 없다.
ALTER TABLE catalog.member_preference_events
    DROP CONSTRAINT member_preference_events_screen_check,
    ADD CONSTRAINT member_preference_events_screen_check
        CHECK (screen IN ('HOME', 'SEARCH', 'CONTENT_DETAIL', 'RECOMMENDATION', 'DISCOVER', 'ARTICLE', 'SHORTS', 'DIRECT'));
