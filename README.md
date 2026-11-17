# ureka-content

> 공통 기준 문서(요구사항·API 계약·ERD·아키텍처·개발 규칙)는 [kdt-ureka/ureka-docs](https://github.com/kdt-ureka/ureka-docs)에 있습니다. 이 저장소 문서와 다르면 ureka-docs가 기준입니다. Docker 등 공통 가이드는 [ureka-docs/guides](https://github.com/kdt-ureka/ureka-docs/tree/main/guides)를 봅니다.

Ureka 콘텐츠 서비스. 작품, 카탈로그(장르·OTT·시기 선택지), 검색, 인물 작품, 최근 검색어, 인기 검색어를 담당합니다. 외부 경로는 `/api/content/v1`, 내부 경로는 `/internal/v1`입니다.

Kotlin 1.9.25 / Spring Boot 3.5.16 / Java 21 / Gradle 8.14.5를 사용합니다. API는 `ureka_API명세서_v1.0`, DB는 ERD 1부(단일 DB `ureka`, 스키마는 Flyway가 만듭니다)를 따릅니다. 공통 코드(`com.ureka.common`: 오류 형식, 토큰 검증, 내부 토큰 필터, 요청 ID, 엄격한 JSON)는 세 Spring 서비스에 같은 내용으로 들어 있습니다.

## Docker로 실행

Docker가 실행 중인 상태에서 이 저장소 폴더 안에서 실행합니다. 이미지 빌드는 테스트 없이 `bootJar`만 합니다(테스트는 PostgreSQL·Redis가 필요해 CI와 로컬에서 돌립니다).

```sh
docker build -t ureka-content:local .
docker run --rm --env-file .env -p 127.0.0.1:8083:8080 ureka-content:local
curl -fsS http://localhost:8083/healthz
curl -fsS http://localhost:8083/readyz
```

- 컨테이너 안 포트는 8080, 호스트 포트는 8083입니다.
- 단독으로 띄우면 DB·Redis가 없어 `/readyz`가 503입니다. 전체를 함께 띄우는 compose는 `kdt-ureka/ureka-local/docker/compose.yml`에 있습니다.

## Java 21로 직접 실행

```sh
./gradlew bootJar
set -a; source .env; set +a
SERVER_PORT=8083 java -jar build/libs/app.jar
```

`.env`는 `.env.example`을 복사해 채웁니다. 여러 서비스를 한 컴퓨터에서 띄울 때 호스트 포트는 README 기준(auth 8081, chat 8082, content 8083, ops 8084, 추천 8000)입니다. 한 번에 띄우는 스크립트는 `kdt-ureka/ureka-local/run.sh`입니다.

## 테스트

테스트는 Docker 없이 `127.0.0.1:54329`의 PostgreSQL(사용자 `postgres`, 비밀번호 없음, DB `ureka_auth_test`·`ureka_content_test`·`ureka_chat_test`)과 `127.0.0.1:63799`의 Redis를 씁니다. `scripts/test-env.sh start`(그만둘 때 `stop`, 상태 `status`)가 macOS(Homebrew)와 Linux(apt) 모두에서 띄웁니다. PostgreSQL 18·pgvector·Redis가 없으면 스크립트가 설치 명령을 알려 주고 멈춥니다. CI는 service container로 같은 포트를 엽니다.

```sh
./gradlew test
```

API 문서는 `API_DOCS_ENABLED=true`일 때 열립니다. 기준 화면은 API 명세서가 정한 **Scalar `/scalar`**이고, `/swagger-ui/index.html`도 같이 제공합니다(토큰을 넣고 호출해 보기 편합니다). 원본 JSON은 `/v3/api-docs`입니다. `/scalar`는 화면 스크립트를 CDN에서 받으므로 망이 막힌 환경에서는 swagger-ui를 씁니다.

## 환경 변수

| 변수 | 설명 |
|---|---|
| `DB_URL`, `DB_USERNAME`, `DB_PASSWORD` | PostgreSQL(pg_trgm). 스키마 `catalog` |
| `REDIS_HOST`, `REDIS_PORT` | 토큰 폐기 확인 |
| `JWT_PUBLIC_KEY` | RS256 공개키 PEM |
| `INTERNAL_SERVICE_TOKEN` | `/internal/**` 수신 토큰. 비어 있으면 모두 401 |
| `CONTENT_SWEEP_INTERVAL` | 인기 검색어 집계 정리 주기 |
| `API_DOCS_ENABLED` | API 문서 공개 여부 |

`/internal/**`는 서비스 간 호출 전용이며 Ingress에 노출하지 않습니다. 검색 집계는 응답과 분리된 작업 스레드가 쓰고, 실패하거나 대기열(1000건)이 차면 그 건만 버립니다.

## 협업 및 배포 원칙

### 선택형 JVM 지표 수집

`observability` 프로필에서만 별도 관리 포트(기본 9091)를 엽니다. `METRICS_SCRAPE_TOKEN`은 업무용 `INTERNAL_SERVICE_TOKEN`과 다른 임의의 값으로 준비합니다. 비어 있거나 공백이면 지표 조회를 거부합니다. 헤더 이름은 기존 `X-Internal-Token`을 유지하지만, `/actuator/prometheus`에 싣는 자격은 수집 전용입니다. 수집 토큰을 업무 `/internal` 자격으로 재사용하지 않습니다.

관리 포트의 `/actuator/health`는 기존 probe 동작을 위해 노출을 유지하고 상세 정보는 공개하지 않습니다. 업무 포트·JWT·내부 업무 API 규칙은 바꾸지 않습니다. 배포 Secret과 9091 NetworkPolicy는 별도 GitOps 리뷰 후 연결합니다.

- 담당: 2026-11-11부터 AI팀(Joonkwakk). CI·Docker·DB 권한 마이그레이션·배포는 CN 리뷰. 자세한 내용은 [docs/HANDOFF.md](docs/HANDOFF.md).

- 작업 브랜치 → PR → main을 사용하며 develop 브랜치는 두지 않습니다.
- dev/prod는 GitOps 환경별 설정으로 구분합니다.
- main 병합은 prod 배포를 뜻하지 않습니다.

