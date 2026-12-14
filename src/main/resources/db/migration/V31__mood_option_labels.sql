-- V31: 기분 선택지 3개의 이름을 PD 시안에 맞춘다 (API-CONTENT-001 moods, REC-002)
--
-- 기준 문서: ureka-docs requirements/ureka_요구사항정의서_v1.0.md REC-002
--   - label만 바꾼다. option_id, code, sort_order는 그대로라서 moodIds를 보내는 쪽은 바뀌지 않는다.
--   - recommend는 이 label을 해석·검색 문장·추천 이유에 쓴다. 바꿔도 된다고 추천 담당자가 확인했다.
--   - '화가 날 때'(ANGRY), '위로가 필요한'(COMFORT)은 바꾸지 않는다.
-- 새 역할이나 GRANT는 없다.

UPDATE catalog.preference_options SET label = '웃고 싶을 때 볼' WHERE kind = 'MOOD' AND code = 'HAPPY';
UPDATE catalog.preference_options SET label = '우울할 때 볼'    WHERE kind = 'MOOD' AND code = 'DEPRESSED';
UPDATE catalog.preference_options SET label = '울고 싶을 때 볼' WHERE kind = 'MOOD' AND code = 'SAD';
