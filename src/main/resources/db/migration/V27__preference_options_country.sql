-- V27: 선호 국가 선택지 8개국 (ureka-docs #157·PR #159, API-CONTENT-001 countries, REC_SETUP-003)
--
-- 기준 문서: ureka-docs api/ureka_API명세서_v1.0.md API-CONTENT-001, db/erd-v1.1 catalog.preference_options
--   - 선호 국가는 preference_options의 새 종류 COUNTRY로 둔다. 시대·상황·기분과 같은 방식이다.
--   - code는 ISO 3166-1 대문자 2자이고 V15가 넣은 catalog.countries에 있는 코드만 쓴다. FK는 걸지 않는다.
--   - label은 한국어 이름, sort_order는 화면 순서(KR·US·JP·CN·GB·FR·CA·HK)다.
-- 새 역할이나 GRANT는 없다.

-- V1이 열 옆에 이름 없이 만든 CHECK다. PostgreSQL이 붙인 이름으로 지운다(이름이 다르면 실패해서 알 수 있다).
ALTER TABLE catalog.preference_options DROP CONSTRAINT preference_options_kind_check;
ALTER TABLE catalog.preference_options ADD CONSTRAINT preference_options_kind_check
    CHECK (kind IN ('CONTENT_TYPE', 'GENRE', 'ERA', 'COUNTRY', 'SITUATION', 'MOOD', 'CATEGORY', 'SUBCATEGORY'));

INSERT INTO catalog.preference_options (option_id, kind, code, label, sort_order) VALUES
 ('00000000-0000-7000-8000-000000000501', 'COUNTRY', 'KR', '한국',   1),
 ('00000000-0000-7000-8000-000000000502', 'COUNTRY', 'US', '미국',   2),
 ('00000000-0000-7000-8000-000000000503', 'COUNTRY', 'JP', '일본',   3),
 ('00000000-0000-7000-8000-000000000504', 'COUNTRY', 'CN', '중국',   4),
 ('00000000-0000-7000-8000-000000000505', 'COUNTRY', 'GB', '영국',   5),
 ('00000000-0000-7000-8000-000000000506', 'COUNTRY', 'FR', '프랑스', 6),
 ('00000000-0000-7000-8000-000000000507', 'COUNTRY', 'CA', '캐나다', 7),
 ('00000000-0000-7000-8000-000000000508', 'COUNTRY', 'HK', '홍콩',   8)
ON CONFLICT DO NOTHING;
