# ureka-content 인계서 (CN → AI팀)

- 작성: 2026-11-10 송준혁(CN)
- 인계일: 2026-11-11
- 받는 사람: AI팀 Joonkwakk (ureka-ingest 적재 담당 겸임)
- 기준 커밋: main `4a6f894` (V13까지), 열린 PR content#30 (V14)

## 1. 한 줄 요약

ureka-content는 **작품 상세·검색 API(Kotlin/Spring)**이자 **content_db 구조(Flyway 마이그레이션)의 주인**이다. 11/11부터 코드와 마이그레이션은 AI팀(Joonkwakk)이 맡는다. CI·이미지·DB 권한(역할·GRANT)·배포는 계속 CN이 확인한다.

## 2. 담당 나누기 (ureka-ingest와 같은 방식)

| 영역 | 담당 | 예시 |
|---|---|---|
| API 코드, 검색·랭킹 로직, 테스트 | **AI팀** | `src/main/kotlin/com/ureka/content/**`, 검색 함수 본문(점수 공식·`policy_version`) |
| 새 마이그레이션 작성 | **AI팀** | V15 이후 표·컬럼·seed 변경 |
| DB 권한·역할이 들어간 마이그레이션 | AI팀 작성 → **CN 리뷰 필수** | `CREATE ROLE`, `GRANT/REVOKE`, `SECURITY DEFINER`, `OWNER TO` |
| CI·Docker·보안 게이트 | **CN** (바꾸면 CN 리뷰) | `.github/**`, `Dockerfile`, `.github/trivyignore.yaml` |
| 배포·시크릿·DB 계정 | **CN** | gitops Helm 값, Secrets Manager, RDS 계정 |
| 공통 인증 코드 | 규진(ureka-common) | `src/main/kotlin/com/ureka/common/**` (복사본, ureka-common으로 옮길 예정) |

> 같은 내용을 ureka-docs README 담당 칸에도 반영한다.

## 3. 저장소 구조 (꼭 알아야 할 것만)

| 위치 | 내용 |
|---|---|
| `ContentController.kt` | 외부 API(`/api/content/v1/...`)와 내부 API(`/internal/...`) 13개 |
| `ContentService.kt`, `ContentRepository.kt`, `jpa/` | JPA + QueryDSL. 복잡한 집계·검색은 네이티브 SQL |
| `src/main/resources/db/migration/` | Flyway V1~V13 (main), V14는 PR #30 |
| `src/test/` | 실제 PostgreSQL(pgvector)로 도는 통합 테스트 |
| `.github/workflows/ci.yml` | PR: 테스트 + 이미지 빌드 + Trivy 검사. main: 같은 검사 후 ECR 게시 |

### 마이그레이션 지도

| 버전 | 내용 |
|---|---|
| V1~V10 | 작품·장르·OTT·인물·검색 기록 등 기본 표 (규진 MVP) |
| V11 | ERD v1.1 정합 |
| V12 | 적재 전용 역할 `<db>_ingest_writer`와 활성 벡터 전환 함수 `rag.activate_embedding` |
| V13 | `catalog.content_genres`를 TMDB 장르 ID(INTEGER) 구조로 변경, 화면 장르 → TMDB 매핑 표 seed |
| V14 (PR #30) | 추천 검색 함수 `rag.search_contents_v1` + 전용 역할 2개 |

## 4. 지금 상태 (11/10 밤)

| 항목 | 상태 | 다음 할 일 |
|---|---|---|
| **content#30 (V14 검색 함수)** | CI 통과, Codex 재검토 지적 모두 반영(`eac9dc9`) | **준우 리뷰**(점수 공식, `policy_version='rag-rerank-v1'`) → 병합 → main 게시 확인 |
| ureka-docs#30 (장르 매핑 기록) | 리뷰 대기 | 준우 확인 3가지 답변 후 병합 |
| 이슈 #28 (Docker 빌드의 Gradle 다운로드) | 열림, 담당 없음 | **CN이 계속 맡음**(S7, 11/26 전) |
| ureka-local `seed.sql` | V13 기준 TMDB 장르 번호로 수정 중 (kdt-ureka/ureka-local#5) | 송준혁(ureka-local 담당)이 처리. 앞으로 content 표가 바뀌어 seed가 깨지면 ureka-local에 이슈로 알림 |

## 5. 반드시 지킬 규칙

1. **이미 병합된 마이그레이션 파일은 절대 고치지 않는다.** 바꿀 게 있으면 새 버전(V15 …)을 만든다. 고치면 이미 적용된 DB에서 Flyway 검증이 실패한다.
2. **마이그레이션은 슈퍼유저가 아닌 계정으로도 돌아야 한다.** 운영 RDS에는 슈퍼유저가 없다. `NonSuperuserMigrationTest`가 이것을 확인하니 항상 통과시킨다.
3. **검색 함수의 오류 형식은 계약이다.** 잘못된 입력은 `SQLSTATE 22023` + `DETAIL '{"domain_code":"INVALID_SEARCH_INPUT"}'`처럼 JSON으로만 거절한다. recommend가 `domain_code`로 400/503을 나눈다. 계약 문서: ureka-docs `db/erd-v1.1/02_검색함수_인터페이스_정의서.md`.
   - **입력 필드를 추가·변경하면 아래 경우를 모두 회귀 테스트한다.** 대표적인 틀린 값 하나만 넣으면 경계값이 빠져나간다(V14 리뷰에서 실제로 반복된 문제).

     | 검사 | 예시 | 기대 결과 |
     |---|---|---|
     | 누락 | 필드 자체가 없음 | `INVALID_SEARCH_INPUT` |
     | `null` | `"group_option_id": null`, `[null]` | `INVALID_SEARCH_INPUT` |
     | 타입 다름 | 문자열 자리에 숫자·객체·배열, 배열 자리에 객체 | `INVALID_SEARCH_INPUT` |
     | 형식 틀림 | UUID 아님, 없는 날짜(`2026-02-30`) | `INVALID_SEARCH_INPUT` |
     | 범위 밖 | 너무 큰 숫자(정수 변환 전 자릿수 제한), 허용 목록 밖, 시작 > 끝, 크기 상한 초과 | `INVALID_SEARCH_INPUT` |
     | 없는 값·비활성 | DB에 없음, `is_active=false`, `is_available=false`(준비 중) | `UNKNOWN_OR_INACTIVE_OPTION` 등 |
     | 정상 입력의 0건 | 조건에 맞는 작품이 없음 | 오류 아님(OK, 빈 목록) |

   - SQL에서 `null`은 `NOT IN`·정규식·`=` 비교를 모두 빠져나간다. 원소마다 `jsonb_typeof`로 타입을 **먼저** 확인한 뒤 값을 비교한다.
   - 한 곳에서 문제를 찾으면 같은 패턴을 함수 전체에서 찾아 같이 고친다.
4. **적재(ingest) 계약을 깨지 않는다.** ureka-ingest는 `<db>_ingest_writer` 역할로 표에 직접 쓴다. 표·컬럼을 바꾸면 V12 권한도 같이 확인하고, ingest 담당(AI팀)에게 알린다.
   - OTT 종료는 삭제가 아니라 `is_available=false`
   - 변경 후 `catalog.refresh_content_searchability(content_id)` 호출
   - 임베딩 활성화는 `rag.activate_embedding(embedding_id)`로만
5. **흐름**: 이슈 → 최신 main → `<타입>/<이슈번호>-<설명>` 브랜치 → PR → 승인 1명 → Squash 병합. `.github/`·`Dockerfile`·권한 마이그레이션은 CN 승인.
6. **비밀값 금지**: AWS 계정 ID, 키, 비밀번호를 코드·PR·이슈에 쓰지 않는다. `.env`는 커밋하지 않는다.

## 6. 개발 환경

- 실행: README의 "Docker로 실행" / "Java 21로 직접 실행". 전체 서비스는 `ureka-local/compose.yml`.
- 테스트: PostgreSQL(pgvector, PG18) `127.0.0.1:54329` + Redis `127.0.0.1:63799`가 필요. Ubuntu는 `scripts/test-env.sh start`, 그 뒤 `./gradlew test`.
- CI는 main을 대상으로 하는 PR에서만 돈다. 다른 PR 위에 쌓은 PR은 base가 main이 될 때까지 CI가 없다(필요하면 PR을 닫았다 다시 열어 실행).

## 7. 알려진 남은 과제

| 과제 | 누가 | 메모 |
|---|---|---|
| spring-webmvc 취약점 예외 2건 만료 2026-12-09 | CN | 뷰 렌더링(XsltView)·SSE fragment를 쓰기 시작하면 즉시 CN에 알림 |
| pgvector 확장이 `catalog` 스키마에 설치됨 | AI팀+CN | 함수에서는 `catalog.vector`, `OPERATOR(catalog.<=>)`처럼 스키마를 붙여 쓴다 |
| content가 auth Redis(`auth:family:*`)를 직접 읽음 (`common/Tokens.kt`) | 규진·CN | ureka-docs#28(JWT 계약) 결정에 따라 정리 |
| 탈퇴 정리 API가 DELETE·PUT 두 경로 모두 열려 있음 | AI팀 | JWT 계약 병합 후 PUT만 남김 |
| 실제 DB(RDS·kind) 없음 | CN | 지금 데이터는 로컬 가짜 데이터뿐. 검증 DB 생성은 S6~S7 |

## 8. 권한·연락

- 저장소 권한: 현재 AI 팀은 **pull(읽기)**만 있다. 인계하려면 **ai 팀을 push로 올려야 한다**(송준혁 승인 필요, 조직 설정 변경).
- 첫 주는 송준혁이 리뷰어로 같이 붙는다. DB 권한·CI 관련 질문은 송준혁에게.
- 참고 기록: 각 PR 본문(#12, #14, #29, #30)에 설계 근거와 검증 결과가 있다.
