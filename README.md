# AIOps-Agent

Endless Trip AIOps AI Core. 리소스 지표 · MongoDB 로그 · 정책 임계값으로 이상을 감지하면 멀티턴 에이전트 (OpenAI 호환 게이트웨이) 가 최적화 조치를 판단 · 실행하고, 판단 기록을 읽기 전용 콘솔로 보여 준다.

## 실행 방법

JDK 27 이 필요하다.

```bash
export AIOPS_CONSOLE_PASSWORD='<콘솔 비밀번호>'   # 필수. 비어 있으면 기동 실패
export AIOPS_WEBHOOK_TOKEN='<웹훅 토큰>'          # 필수. 비어 있으면 기동 실패
./mvnw spring-boot:run
./mvnw verify                                       # 테스트 (Docker 필요 — Testcontainers 로 MongoDB 를 띄운다)
```

`/actuator/health` 만 인증 없이 열려 있고, 나머지 경로는 HTTP Basic 인증이 필요하다.

| 환경변수 | 필수 | 기본값 | 설명 |
|---|---|---|---|
| `AIOPS_CONSOLE_PASSWORD` | 예 | 없음 | 운영자 콘솔 비밀번호 |
| `AIOPS_CONSOLE_USERNAME` | 아니오 | `admin` | 운영자 콘솔 계정 |
| `AIOPS_MONGODB_URI` | 아니오 | `mongodb://localhost:27017/aiops` | MongoDB 접속 URI |
| `AIOPS_WEBHOOK_TOKEN` | 예 | 없음 | Alertmanager 웹훅 bearer 토큰 |
| `AIOPS_PROMETHEUS_URL` | 아니오 | `http://localhost:9090` | Prometheus 주소 (임계값 판정용 조회) |
| `AIOPS_MODE` | 아니오 | `DRY_RUN` | `OFF` · `DRY_RUN` · `AUTO`. `OFF` 면 웹훅을 받아도 아무것도 하지 않는다 |

## 콘솔

기동 후 `http://localhost:8080/` 에서 "AI 판단 내역" (`index.html`), 행을 열면 "판단 상세" (`decision.html?id=DEC-…`) 가 열린다.
`src/main/resources/static/` 의 정적 HTML · CSS · JS 이고 빌드 도구 · 외부 CDN 이 없다. 같은 출처의 조회 API (`/api/v1/aiops/decisions`) 를 읽기만 하며,
정적 파일도 HTTP Basic 인증 뒤에 있다. 글꼴은 Pretendard Variable · IBM Plex Mono 를 먼저 쓰고 없으면 시스템 글꼴로 폴백한다.

## API (HTTP Basic, 읽기 전용)

| 경로 | 설명 |
|---|---|
| `GET /api/v1/aiops/decisions` | 판단 기록 목록 (최신순) + 기간 집계 `summary` · 필터 선택지 `facets` |
| `GET /api/v1/aiops/decisions/{id}` | 판단 기록 상세. 없으면 404 |

목록 쿼리 (모두 선택): `hours` (1~720, 기본 24), `outcome` (enum 또는 `NEEDS_CHECK`), `resource`, `event` (정확히 일치), `q` (id · 이벤트 · 판단 · 근거 부분 일치), `page` (1부터), `size` (1~100, 기본 8).
`summary` · `facets` 는 `hours` 만 따르고 다른 필터와 무관하다. 에러는 ProblemDetail + `code` (`ERR_VALIDATION` 400 · `ERR_UNAUTHORIZED` 401 · `ERR_DECISION_NOT_FOUND` 404).
기동 시 `aiops_decisions.decidedAt` 내림차순 인덱스를 만든다.

## 트리거 (Alertmanager 웹훅)

`POST /internal/v1/alerts` — `Authorization: Bearer <AIOPS_WEBHOOK_TOKEN>` (HTTP Basic 대상이 아니다. 없거나 틀리면 401 `ERR_UNAUTHORIZED`).
본문은 Alertmanager 웹훅 형식이고, 알림 라벨 `aiops_target` 이 `application.yaml` 의 `aiops.policy.targets` 키와 같은 `firing` 알림만 처리한다. 처리에 성공하면 `202` (무시한 알림도 포함). Prometheus 조회 실패 등 처리 중 예외는 `5xx` 로 나가 Alertmanager 가 재시도한다.

1. 대상의 규칙 PromQL 을 Prometheus 로 조회해 `score = Σ weight·max(0, (값−임계값)/임계값)` 를 계산한다. `score ≥ 1.0` 이거나 `critical` 규칙이 임계값을 넘으면 통과. 모든 지표가 비면 이벤트를 만들지 않는다.
2. 억제 순서: `alert-only` 대상 → 점수 미달 → 같은 대상 `OPEN` 이벤트 (병합) → 활성 판단 (`IN_PROGRESS` · `PENDING_APPROVAL` 이 `active-decision-window` 안, `SUPPRESSED`/`ACTIVE_DECISION`) → 쿨다운 (`EXECUTED` 판단이 `cooldown` 안, `SUPPRESSED`/`COOLDOWN`).
3. 통과하면 `aiops_events` 에 `OPEN` 으로 저장하고 `IncidentHandler` 를 비동기로 한 번 부른다. 대상당 `OPEN` 이벤트는 부분 유니크 인덱스로 하나만 둔다 (기동 시 생성).
4. 현재 `IncidentHandler` 는 로그만 남기고 이벤트를 `CLOSED` 로 닫는 임시 구현이다.
