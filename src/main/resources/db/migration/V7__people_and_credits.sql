-- 인물과 크레딧을 ERD v1.0 구조로 옮긴다.
-- person_id가 UUID에서 TMDB 인물 ID(BIGINT)로 바뀐다. 둘 사이 대응 규칙이 없어 기존 인물 행은 버린다.
-- 지금 들어 있는 것은 로컬 확인용 임시 데이터뿐이고, 실제 인물은 CSV 백필에서 채운다.
-- role 값도 ERD 표기(cast/director/creator)를 쓴다. API 응답의 ACTOR/DIRECTOR는 코드에서 바꾼다.

DROP TABLE catalog.content_people;
DROP TABLE catalog.people;

CREATE TABLE catalog.people (
    person_id     BIGINT NOT NULL,
    name          TEXT,
    original_name TEXT,
    profile_path  TEXT,
    PRIMARY KEY (person_id),
    CHECK (person_id > 0),
    CHECK (name IS NULL OR char_length(btrim(name)) > 0),
    CHECK (original_name IS NULL OR char_length(btrim(original_name)) > 0),
    CHECK (profile_path IS NULL OR char_length(btrim(profile_path)) > 0),
    CHECK (name IS NOT NULL OR original_name IS NOT NULL)
);

-- 인물 이름 검색(ilike + similarity)에 쓴다. 구조 DDL에는 없고 운영 인덱스다.
CREATE INDEX catalog_people_name_trgm_idx ON catalog.people USING gin (name public.gin_trgm_ops);

CREATE TABLE catalog.content_credits (
    content_id     UUID NOT NULL REFERENCES catalog.contents (content_id) ON DELETE CASCADE,
    person_id      BIGINT NOT NULL REFERENCES catalog.people (person_id) ON DELETE RESTRICT,
    role           TEXT NOT NULL,
    billing_order  SMALLINT,
    character_name TEXT,
    is_major_cast  BOOLEAN DEFAULT false NOT NULL,
    PRIMARY KEY (content_id, person_id, role),
    CHECK (role IN ('cast', 'director', 'creator')),
    CHECK (billing_order IS NULL OR billing_order >= 0),
    CHECK (role <> 'cast' OR billing_order IS NOT NULL),
    CHECK (character_name IS NULL OR char_length(btrim(character_name)) > 0),
    CHECK (role = 'cast' OR character_name IS NULL),
    CHECK (role = 'cast' OR NOT is_major_cast)
);

CREATE UNIQUE INDEX catalog_cast_order_uq ON catalog.content_credits (content_id, billing_order) WHERE role = 'cast';
CREATE INDEX catalog_content_credits_person_idx ON catalog.content_credits (person_id, role, content_id);
