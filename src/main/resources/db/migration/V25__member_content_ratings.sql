-- V25: 회원별 작품 별점·한줄평 표 (ureka-docs PR #132·#139, ureka-content 이슈 #61)
--
-- 기준 문서: ureka-docs db/erd-v1.1/회원별_작품_별점_DB_계약.md
--   - 회원·작품 조합당 한 행이다. user_id는 회원 JWT의 sub다. 회원 정보는 다른 DB에 있어 FK를 걸지 않는다.
--   - 작품을 영구 삭제하면 그 작품의 평가도 함께 지운다(ON DELETE CASCADE).
--   - rating_half_steps는 API 별점의 두 배다(0.5점 = 1, 5.0점 = 10).
--   - review_text는 애플리케이션이 정규화한 평문이다. DB는 길이만 다시 확인한다.
-- 새 역할이나 GRANT는 없다. 이 표는 content 서비스의 기본 접속 계정만 읽고 쓴다.
CREATE TABLE catalog.member_content_ratings (
    user_id           UUID        NOT NULL,
    content_id        UUID        NOT NULL REFERENCES catalog.contents (content_id) ON DELETE CASCADE,
    rating_half_steps SMALLINT    NOT NULL,
    review_text       TEXT,
    created_at        TIMESTAMPTZ NOT NULL,
    updated_at        TIMESTAMPTZ NOT NULL,
    PRIMARY KEY (user_id, content_id),
    CHECK (rating_half_steps BETWEEN 1 AND 10),
    CHECK (review_text IS NULL OR char_length(review_text) BETWEEN 1 AND 200)
);

-- 작품을 지울 때 FK가 content_id로 평가 행을 찾는다. 기본 키는 user_id가 앞이라 이 조회에 쓰이지 않는다.
CREATE INDEX member_content_ratings_content_id_idx ON catalog.member_content_ratings (content_id);

COMMENT ON TABLE catalog.member_content_ratings IS '회원별 작품 별점·한줄평. 회원·작품 조합당 한 행';
COMMENT ON COLUMN catalog.member_content_ratings.user_id IS '회원 JWT의 sub. 다른 DB의 회원이라 FK 없음';
COMMENT ON COLUMN catalog.member_content_ratings.rating_half_steps IS 'API 별점의 두 배. 1(0.5점)~10(5.0점)';
COMMENT ON COLUMN catalog.member_content_ratings.review_text IS '정규화한 한줄평 평문. 없으면 NULL';
COMMENT ON COLUMN catalog.member_content_ratings.created_at IS '최초 등록 시각. 수정해도 바뀌지 않는다';
COMMENT ON COLUMN catalog.member_content_ratings.updated_at IS '별점이나 한줄평이 실제로 달라진 마지막 시각';
