-- 검색 함수 v2·v3: 함수 안에서 nested loop 결합을 끈다 (ureka-content 이슈 #74)
--
-- 증상: OTT 조건(ott_provider_ids)과 드라마·예능 조건(media: series, variety)이 함께 오면 함수가 15초를
--   넘겨 recommend가 504로 끝난다.
-- 원인(이슈 #74의 로컬 실행 계획): filtered 단계는 MATERIALIZED인 base를 읽는다. base에는 통계가 없어서
--   DB가 남을 작품 수를 실제보다 훨씬 작게 예상하고(예능 + OTT: 예상 15편, 실제 1,510편), 그 때문에
--   문서·벡터·외부 ID 표를 nested loop로 붙인다. 이슈 #63과 같은 약점이 다른 조건에서 드러난 것이다.
--
-- 이 파일은 함수의 설정만 바꾼다. 함수 본문은 그대로다.
--   - enable_nestloop = off는 계산 방법만 바꾼다. 같은 요청에 같은 결과를 돌려준다.
--   - 설정은 함수가 실행되는 동안에만 적용되고, 함수가 끝나면 호출한 쪽의 값으로 돌아간다.
--   - 입력, 출력, 오류 형식(계약), 소유자, SECURITY DEFINER, search_path, 실행 권한은 그대로다.
--
-- 주의: CREATE OR REPLACE FUNCTION은 함수의 설정을 새 정의에 적힌 것으로 바꾼다. 앞으로 v2·v3 함수를
--   다시 정의하는 마이그레이션은 함수 머리에 "SET enable_nestloop = off"를 함께 적어야 한다. 빠지면
--   SearchContentsV2Test·SearchContentsV3Test의 함수 설정 확인이 실패한다.
--
-- 남은 일: 예상 작품 수가 틀리는 원인(base에서 먼저 거르지 않는 구조)은 이 파일이 고치지 않는다.
--   v1 함수는 고치지 않는다(recommend는 v2·v3을 쓴다).

-- 함수는 전용 소유자 역할의 것이다. 설정을 바꾸려면 그 역할의 멤버여야 하므로, V20·V21·V26과 같은
-- 방식으로 이 파일 안에서만 멤버십을 받고 끝에서 회수한다.
DO $$
BEGIN
    EXECUTE format('GRANT %I TO %I WITH INHERIT TRUE, SET TRUE',
        current_database() || '_rag_search_definer', current_user);
END $$;

ALTER FUNCTION rag.search_contents_v2(catalog.vector, jsonb) SET enable_nestloop = off;
ALTER FUNCTION rag.search_contents_v3(catalog.vector, jsonb) SET enable_nestloop = off;

DO $$
BEGIN
    EXECUTE format('REVOKE %I FROM %I',
        current_database() || '_rag_search_definer', current_user);
END $$;
