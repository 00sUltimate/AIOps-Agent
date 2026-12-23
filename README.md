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
| `AIOPS_MODE` | 아니오 | `DRY_RUN` | `OFF` · `DRY_RUN` · `AUTO`. `OFF` 면 웹훅을 받아도 아무것도 하지 않는다. `DRY_RUN` 은 판단만 기록하고 실행하지 않는다 |
| `AWS_REGION` | 아니오 | `ap-northeast-2` | AWS 리전 (판단 기록의 `region` 에도 쓰인다). 자격증명은 SDK 기본 체인 (환경변수 · 태스크/인스턴스 역할) |
| `AIOPS_LOG_COLLECTION` | 아니오 | `app_logs` | `query_logs` 도구가 읽는 MongoDB 로그 컬렉션 (필드는 아래 "로그 컬렉션") |
| `AIOPS_LLM_BASE_URL` | 아니오 | 없음 | OpenAI 호환 게이트웨이 (예 `https://gateway.example/v1`). Responses API (`/responses`) 를 지원해야 한다 |
| `AIOPS_LLM_API_KEY` | 아니오 | 없음 | 게이트웨이 API 키 |
| `AIOPS_LLM_MODEL` | 아니오 | 없음 | 모델 이름. LLM 셋 중 하나라도 비면 기동은 되고 (경고 로그) 모든 판단이 기본 정책 `NO_ACTION` 이 된다 |
| `AIOPS_ECS_CLUSTER` · `AIOPS_ECS_SERVICE` | 아니오 | 없음 | 오토 스케일링 최대치 조정 · 태스크 중지 대상 ECS 서비스의 이름 (ARN 아님). 비면 해당 도구 · 조치가 막힌다 |
| `AIOPS_ECS_MAX_COUNT` | 아니오 | `6` | `ECS_SET_MAX` 로 올릴 수 있는 최대 태스크 수의 절대 상한 |
| `AIOPS_ECS_DEFAULT_MAX_COUNT` | 아니오 | `4` | 부하가 끝난 뒤 되돌릴 평시 최대 태스크 수. 인프라가 만든 최대치와 같게 둔다. `AIOPS_ECS_MAX_COUNT` 보다 크면 기동 실패 |
| `AIOPS_TARGET_GROUP_ARN` | 아니오 | 없음 | `describe_target_health` 대상 그룹 |
| `AIOPS_ASG_NAMES` | 아니오 | 없음 | 조회 · desired 변경을 허용할 ASG 이름 (쉼표 구분 allowlist). desired 는 늘리기만 허용하고 (예외는 축소 이벤트에서 데이터 계층 ASG 의 1 → 0), 이 목록은 구성원 재부팅 허용 범위도 정한다. 목록의 ASG 가 실제로 없으면 재부팅 제안이 모두 `STATE_UNAVAILABLE` 로 막힌다 |
| `AIOPS_POSTGRES_ASG_NAME` · `AIOPS_REDIS_ASG_NAME` · `AIOPS_MONGODB_ASG_NAME` | 아니오 | 없음 | 계층별 2번째 노드 ASG 이름. 같은 이름이 `AIOPS_ASG_NAMES` 에도 있어야 하고, 그 ASG 는 그 계층의 이벤트만 조정한다. 두 계층에 같은 이름을 넣으면 기동 실패. **이름을 설정하지 않은 계층의 ASG 는 `AIOPS_ASG_NAMES` 에 넣지 않는다** (주인을 알 수 없어 `ecs:was-api` 이벤트가 조정할 수 있다). 비면 그 계층의 `ASG_SET_DESIRED` 를 `TARGET_NOT_CONFIGURED` 로 막고 경고 로그 · 판단 타임라인에 남긴다 |
| `AIOPS_REBOOTABLE_INSTANCE_IDS` | 아니오 | 없음 | 재부팅을 허용할 EC2 인스턴스 ID (쉼표 구분). allowlist ASG 의 구성원도 허용하되 그 ASG 를 다룰 수 있는 대상의 이벤트에서만이다. 허용 목록 ASG 의 구성원이면 이 목록에 있어도 ASG 소유 규칙이 우선한다. 이 목록에는 계층 제한이 없으므로 데이터 계층 primary 를 넣지 않는다 |

## 로그 컬렉션

`query_logs` 가 읽는 컬렉션 (`AIOPS_LOG_COLLECTION`) 의 문서 형태. `stack_trace` 는 조회 결과에서 빠진다.

| 필드 | 타입 | 설명 |
|---|---|---|
| `timestamp` | Date | 로그 시각 |
| `level` | String | 로그 레벨 |
| `message` | String | 로그 원문. 예외가 있으면 뒤에 ` \| <근본 원인 첫 줄>` 이 붙는다 |
| `logger` | String | 로거 이름 |
| `thread` | String | 스레드 이름 |
| `stack_trace` | String | 예외가 있을 때만, 최대 약 8KB |
| `task` | String | ECS 태스크 ID |

## 콘솔

기동 후 `http://localhost:8080/` 에서 "AI 판단 내역" (`index.html`), 행을 열면 "판단 상세" (`decision.html?id=DEC-…`) 가 열린다.
`src/main/resources/static/` 의 정적 HTML · CSS · JS 이고 빌드 도구 · 외부 CDN 이 없다. 같은 출처의 조회 API (`/api/v1/aiops/decisions` · `/status` · `/policy`) 를 읽기만 하며,
정적 파일도 HTTP Basic 인증 뒤에 있다. 글꼴은 Pretendard Variable · IBM Plex Mono 를 먼저 쓰고 없으면 시스템 글꼴로 폴백한다.
목록과 진행 중 · 승인 필요 판단의 상세는 탭이 보일 때 1초마다 다시 조회하고, 실패하면 마지막으로 받은 값을 둔 채 경고를 보인다. 헤더의 연결 상태는 마지막 조회 결과를 따른다.
AI 가 판단 중인 건도 "진행 중" 으로 목록 · 상세에 보인다 (AI 호출 전에 `IN_PROGRESS` 로 저장하고, 끝나면 같은 기록을 최종 결과로 갱신한다).
헤더는 실행 모드 (`/status` 의 `mode`) 를 함께 보인다. 연결 상태는 화면의 본 조회 (목록 · 상세 · 정책) 만 따르고, 응답이 10초 안에 없으면 실패로 본다.

- 목록 위 "현재 상태": 대상별 규칙의 현재 값 · 임계 · 초과 여부 (`/status`, 1초마다 갱신). 규칙 조회가 실패한 대상은 "지표 조회 실패", 값이 없으면 "—" 와 "값 없음", alert-only 대상은 "알림만 받음". 조회가 실패해도 목록은 그대로 보이고 경고는 이 영역 안에만 뜬다.
- "정책 설정" (`policy.html`, 현재 상태의 "정책 보기"): `/policy` 의 공통 설정 · 대상별 쿨다운 · 검증 지연 (따로 정한 대상만) · 규칙 (임계 · 가중치 · 심각도, PromQL 은 접힘) · 축소 규칙 (임계) 을 읽기 전용으로 보인다.
- 판단 상세의 "트리거": 그 판단을 부른 이벤트의 종류 (과부하 · 축소 후보) · 점수 · 상태 · 규칙별 값. 같은 대상 알림이 열린 이벤트에 병합될 때마다 점수 · 규칙 값이 덮어써지므로 마지막으로 갱신된 값이다. `trigger` 가 없으면 카드가 없다.
- 판단 상세의 "판단 전후 지표": 규칙마다 SVG 선 차트 (임계선 · 판단 시각 마커 · 수집 공백에서 끊김, 스크린리더용 요약). 값이 NaN · ±Inf 인 시점과, 이웃 샘플 간격이 `stepSec` 의 1.5 배를 넘어 응답에서 빠진 구간을 수집 공백으로 보인다 와 "표로 보기". 상세와 따로 불러오며 실패 (502 · 시간 초과) 는 이 카드 안에서만 "다시 시도" 로 보인다. 진행 중 판단은 1초마다 다시 받는다.

## API (HTTP Basic, 읽기 전용)

| 경로 | 설명 |
|---|---|
| `GET /api/v1/aiops/decisions` | 판단 기록 목록 (최신순) + 기간 집계 `summary` · 필터 선택지 `facets` |
| `GET /api/v1/aiops/decisions/{id}` | 판단 기록 상세 + 그 판단을 부른 이벤트 `trigger` (`eventId` · `kind` (`OVERLOAD` · `SCALE_IN`) · `score` · `status` · `openedAt` · 이벤트가 저장한 규칙 결과 `rules`). 이벤트가 없으면 `trigger: null`. 판단이 없으면 404 |
| `GET /api/v1/aiops/decisions/{id}/metrics` | 판단 대상의 정책 규칙 (축소 이벤트의 판단이면 축소 규칙) PromQL 을 `query_range` 로 조회한 시계열. 창은 판단 30분 전 ~ 15분 뒤 (현재 시각까지), 60초 간격. `points` 는 `[epochSec, 값 또는 null]` (NaN · ±Inf 는 null). 규칙이 없는 대상은 `series: []`. 판단이 없으면 404, Prometheus 조회 실패는 502 |
| `GET /api/v1/aiops/status` | 실행 모드와 대상별 규칙의 현재 값 (요청 시점 instant 조회). 한 규칙의 조회 실패는 그 규칙 `value: null` · 그 대상 `stale: true` 로 표시하고 200. 이벤트 · 판단 · AI 호출을 만들지 않는다 |
| `GET /api/v1/aiops/policy` | `aiops.policy` 설정 (AI 호출 상한 · 최소 신뢰도 · 활성 판단 창 · 재판단 억제 시간 · 점수 허용 폭 · 검증 지연 · 대상별 규칙). 기간은 ISO-8601 (`PT15M`). 접속 정보 · 비밀값은 내리지 않는다 |

목록 쿼리 (모두 선택): `hours` (1~720, 기본 24), `outcome` (enum 또는 `NEEDS_CHECK`), `resource`, `event` (정확히 일치), `q` (id · 이벤트 · 판단 · 근거 부분 일치), `page` (1부터), `size` (1~100, 기본 8).
`summary` · `facets` 는 `hours` 만 따르고 다른 필터와 무관하다. 에러는 ProblemDetail + `code` (`ERR_VALIDATION` 400 · `ERR_UNAUTHORIZED` 401 · `ERR_DECISION_NOT_FOUND` 404 · `ERR_METRICS_UNAVAILABLE` 502).
기동 시 `aiops_decisions.decidedAt` 내림차순 인덱스를 만든다.

## 트리거 (Alertmanager 웹훅)

`POST /internal/v1/alerts` — `Authorization: Bearer <AIOPS_WEBHOOK_TOKEN>` (HTTP Basic 대상이 아니다. 없거나 틀리면 401 `ERR_UNAUTHORIZED`).
본문은 Alertmanager 웹훅 형식이고, 알림 라벨 `target` 이 `application.yaml` 의 `aiops.policy.targets` 키와 같은 `firing` 알림만 (`notify_only="true"` 라벨이 붙은 알림 전용 알림은 제외) 처리한다. `scale_in="true"` 라벨이 붙은 알림은 아래 "축소 이벤트" 로, 나머지는 과부하 이벤트로 다룬다. 처리에 성공하면 `202` (무시한 알림도 포함). Prometheus 조회 실패 등 처리 중 예외는 `5xx` 로 나가 Alertmanager 가 재시도한다.

1. 대상의 규칙 PromQL 을 Prometheus 로 조회해 `score = Σ weight·max(0, (값−임계값)/임계값)` 를 계산한다. `score ≥ 1.0` 이거나 `critical` 규칙이 임계값을 넘으면 통과. 모든 지표가 비면 이벤트를 만들지 않는다.
2. 억제 순서: `alert-only` 대상 → 점수 미달 → 같은 대상 · 같은 종류의 `OPEN` 이벤트 (병합) → 활성 판단 (`IN_PROGRESS` · `PENDING_APPROVAL` 이 `active-decision-window` 안, `SUPPRESSED`/`ACTIVE_DECISION`) → 쿨다운 (`EXECUTED` 판단이 `cooldown` 안, `SUPPRESSED`/`COOLDOWN`) → 조치 없이 끝난 판단 (`SUPPRESSED`/`UNCHANGED_SITUATION`). 과부하 알림의 활성 판단 · 쿨다운은 축소 이벤트에서 나온 판단과 WAS 최대치 복원 기록을 세지 않는다.
   마지막 것은 같은 대상의 직전 AI 판단이 `NO_ACTION` · `DRY_RUN` · `POLICY_BLOCKED` · `EXECUTION_FAILED` 이고, 그 기록의 `decidedAt` (판단이 끝난 시각이 아니라 이벤트를 감지한 시각) 이 `rejudge-suppress-window` (`aiops.policy`, 기본 30분, `0s` 면 끔) 안일 때다. LLM 을 부르지 않은 기본 정책 기록 (상한 도달 · 설정 없음) 과 조치 없이 끝난 다른 종류의 판단은 직전 판단으로 치지 않는다. 직전 AI 판단 뒤에 WAS 최대치가 복원됐으면 억제하지 않는다.
   그 판단 때보다 나빠졌으면 억제하지 않고 다시 판단한다. 나빠짐은 ① 그때 넘지 않았던 규칙이 넘었거나 ② 어느 한 규칙의 점수 몫 (`weight·max(0, (값−임계값)/임계값)`) 이나 ③ 합산 점수가 `기준 + rejudge-score-margin × max(1, 기준)` (`aiops.policy`, 기본 0.1 — 기준이 1 미만이면 +0.1, 1 이상이면 +10%) 을 넘었거나 ④ WAS 과부하에서 그때는 태스크가 최대치에 닿지 않았는데 지금은 닿은 것이다 (`ECS_SET_MAX` 를 허용하는 태스크 상태와 같다. ECS 가 설정되지 않았거나 조회에 실패하면 닿지 않은 것으로 본다). 기준은 이벤트의 `judged` (판단을 시작할 때의 점수 · 넘은 규칙별 몫 · 최대치 도달 여부 `atMax`) 이고 병합으로 바뀌지 않는다. `judged` 가 없는 예전 이벤트는 저장된 `score` · `rules` 로 비교하고, `atMax` 가 없으면 닿지 않았던 것으로 본다.
   억제된 알림은 `aiops_events` 에 `SUPPRESSED` 와 사유로 남고 LLM 을 부르지 않는다.
   재판단 억제의 한계:
   - 비율 지표는 점수에 상한이 있어, 직전 판단 때 이미 약 93% 이상이면 점수만으로는 억제 시간 안에 다시 판단하지 않는다.
   - 모드를 바꾸거나 (`DRY_RUN` → `AUTO`) 설정을 고쳐 재시작해도 이전 기록이 남아 있어, 같은 상황은 억제 시간만큼 판단하지 않는다.
   - 회복 (`resolved`) 은 기록하지 않으므로, 억제 시간 안에 회복했다가 비슷한 수준으로 재발해도 억제된다.
3. 통과하면 `aiops_events` 에 `OPEN` 으로 저장하고 `IncidentHandler` 를 비동기로 한 번 부른다. 대상당 `OPEN` 이벤트는 부분 유니크 인덱스로 하나만 둔다 (기동 시 생성).
4. 판단이 끝나면 (처리 중 예외가 나도) 이벤트를 `CLOSED` 로 닫는다.

데이터 계층 대상 (`postgres:main` · `redis:main` · `mongodb:main`) 의 규칙은 `critical` 이라 임계값을 넘으면 바로 통과한다. `ASG_SET_DESIRED` 로는 그 계층의 2번째 노드 ASG 만 조정한다 (`EC2_REBOOT` 의 ASG 구성원 재부팅도 같은 소유 규칙을 따른다. `ECS_SET_MAX` 등 다른 조치와 고정 재부팅 목록은 계층으로 제한하지 않는다). ASG 의 원하는 수를 줄이는 제안은 축소 이벤트에서만 허용한다. 설정 파일 · 명령행 인자의 `aiops.policy` 에 모르는 키가 있으면 기동이 실패한다 (환경 변수로 준 키는 검사하지 않는다).

| 대상 | 규칙 (임계) | DockerSource 알림 |
|---|---|---|
| `postgres:main` | 연결 비율 80% · 호스트 CPU 75% | `PostgresConnectionsHigh` · `PostgresHostCpuHigh`. `PostgresLockWaiters` 도 같은 대상으로 들어와 이 두 규칙을 평가한다 (락 규칙은 없다) |
| `redis:main` | 호스트 CPU 75% | `RedisHostCpuHigh`. `RedisMemoryHigh` 는 알림 전용이다 |
| `mongodb:main` | 호스트 CPU 75% | `MongodbHostCpuHigh` |

### 축소 이벤트 (`SCALE_IN`)

`scale_in="true"` 알림 (`PostgresScaleInCandidate` · `RedisScaleInCandidate` · `MongodbScaleInCandidate`) 은 대상의 `scale-in-rules` 를 평가한다. **모든 규칙에 값이 있고 모두 임계 미만일 때만** 축소 이벤트를 만든다 (과부하 규칙과 반대로 값이 없으면 불통과).
축소 규칙이 없거나 ASG 이름이 비어 있는 대상의 축소 알림은 경고 로그만 남기고 끝난다 — `ecs:was-api` 의 `WasScaleInCandidate` 가 여기에 해당한다.

| 대상 | 축소 규칙 (임계) |
|---|---|
| `postgres:main` | 두 노드 CPU 합 40% · 두 노드 연결 합 50% (`max_connections` 하나 대비) · 복제 지연 10초 |
| `redis:main` | 두 노드 CPU 합 40% · 복제 지연 10초 |
| `mongodb:main` | 두 노드 CPU 합 40% · 복제 지연 30초 |

**임계는 부하 측정 전의 임시값이다.** 합은 두 노드가 모두 수집될 때만 값이 있다. 복제 지연은 Redis · MongoDB 는 복제본이 붙어 있을 때만 값이 있지만, PostgreSQL 은 끊긴 복제본도 0 으로 보여 지연 규칙을 통과한다 (비동기 복제본을 빼는 일이라 주 노드 데이터에는 영향이 없다). 규칙의 `weight` · `severity` 는 형식상 필요하지만 축소 판정에 쓰지 않는다.

- 과부하가 우선한다. 과부하 이벤트가 열려 있거나 활성 판단 · 쿨다운 중이면 축소 알림은 `SUPPRESSED` 로 남기고 버린다. 축소 이벤트가 열려 있을 때 (판단 · 실행 · 검증 중) 과부하 알림이 통과하면 축소 이벤트를 닫고 과부하를 판단한다. 아직 실행하지 않은 축소 제안은 `EVENT_CLOSED` 로 막힌다.
- 활성 판단 · 쿨다운이 종류를 가리지 않는 것은 축소 알림에만 그렇다. 과부하 알림은 과부하 판단에만 억제되므로, 축소가 진행 중이거나 막 끝났어도 노드를 다시 늘릴 수 있다.
- 조치 없이 끝난 축소 판단 (`DRY_RUN` 포함) 뒤에는 `rejudge-suppress-window` 동안 축소를 다시 판단하지 않는다.
- 축소 조치는 코어가 재시도하지 않는다 (AWS SDK 의 자체 재시도는 아래 한계). 한 번 실패하면 `EXECUTION_FAILED` 로 끝나고, `rejudge-suppress-window` 가 지난 뒤의 알림에서 다시 판단한다.
- 축소 판단도 `ai-calls-per-hour-limit` 을 함께 쓴다.

축소 이벤트의 한계:
- 실행 직전 재검사를 통과한 뒤 `SetDesiredCapacity` 호출이 끝나기 전에 과부하가 판단 · 실행까지 마치면, 늦게 도착한 축소가 노드를 다시 줄일 수 있다. 보통은 AWS 호출 한 번의 시간이지만, 응답이 없으면 AWS SDK 가 스스로 재시도해 (30초씩 3회) 최대 약 90초다. 이 재시도 사이에는 정책을 다시 검사하지 않는다. 이때 과부하 판단이 조치 없이 끝났다면 재판단 억제도 적용된다.
- 축소 판단 · 실행 · 검증 중에 프로세스가 죽으면 `IN_PROGRESS` 기록이 남아 축소 감지 시각부터 `active-decision-window` (기본 15분) 동안 그 대상의 축소를 판단하지 않는다 (과부하는 판단한다).
- LLM 설정이 없거나 호출 상한에 도달하면 기본 정책 기록은 재판단 억제의 기준이 아니어서, 2번째 노드가 떠 있고 한가한 동안 재알림마다 축소 판단 기록 (`NO_ACTION`) 이 쌓인다.

## 에이전트 코어 (`agent` 패키지)

이벤트 하나당 판단 기록 (`DEC-yyyyMMdd-NNN`) 하나를 남긴다.

1. 최근 1시간 동안 LLM 을 실제로 부른 판단 (`decidedBy=AI` 이거나 `aiError` 가 있는 것 — 실패한 호출도 센다) 수가 `ai-calls-per-hour-limit` 이상이거나 LLM 설정이 비면 AI 를 부르지 않고 `DEFAULT_POLICY` · `NO_ACTION`.
2. 멀티턴 tool calling (Responses API, `POST {base-url}/responses`, `store: false`). 턴마다 직전 응답의 출력 항목 (추론 포함) 을 그대로 되돌려 보내며, 추론 항목은 판단 기록에 저장하지 않는다. 읽기 전용 도구 `query_metrics` · `query_logs` · `describe_ecs_service` · `describe_ecs_scaling` · `describe_asg` · `describe_target_health` · `list_recent_decisions` 를 부르다 `submit_decision` 으로 끝낸다.
   `max-turns` · `total-timeout` 초과는 `TIMEOUT`, HTTP 오류는 `ERROR` (사유에 상태 코드와 비밀을 가린 응답 본문 앞 500자를 남긴다. 401 은 JDK HTTP 클라이언트가 본문을 버려 상태 코드만 남는다), 인자 계약 위반은 `INVALID_OUTPUT` 으로 기록하고 `DEFAULT_POLICY` · `NO_ACTION`.
   LLM 으로 나가는 내용과 저장하는 `transcript` 는 비밀 가림 (`password` · `secret` · `token` · `api key` · `authorization` 값, `Bearer …`, `AKIA…`, URI 의 `user:pass@`) 을 거친다.
3. 정책 검사 (AI 출력보다 우선): `NO_ACTION` L1 · `ECS_SET_MAX` · `ECS_STOP_TASK` · `ASG_SET_DESIRED` · `EC2_REBOOT` L2 · `PROPOSE_CHANGE` L3 (`PENDING_APPROVAL`) · 그 밖 L4 (`UNKNOWN_ACTION`).
   위반 코드: `LOW_CONFIDENCE` · `TARGET_NOT_CONFIGURED` · `NOT_SCALE_OUT` · `SCALE_IN_NOT_ALLOWED` · `NOT_SCALE_IN` · `SCALE_IN_RULES_NOT_MET` · `EVENT_CLOSED` · `OUT_OF_RANGE` · `STEP_TOO_LARGE` · `DEPLOYMENT_IN_PROGRESS` · `NOT_AT_MAX` · `TASKS_PENDING` · `TOO_FEW_RUNNING_TASKS` · `TASK_NOT_IN_SERVICE` · `ASG_NOT_ALLOWED` · `INSTANCE_NOT_ALLOWED` · `STATE_UNAVAILABLE` (상태 조회 실패 — 막는다).
   `ECS_SET_MAX` 는 태스크 수를 직접 바꾸지 않고 ECS 서비스 오토 스케일링의 최대치만 올린다 (최소치는 그대로). 새 최대치가 현재 최대치보다 크고 `max-count` 이하 · 증가폭 `max-step` 이하이며, 원하는 태스크 수 (desired) 와 실행 중 태스크 수가 모두 현재 최대치와 같고 (아니면 `NOT_AT_MAX`) 대기 중 태스크 (`TASKS_PENDING`) 와 진행 중 배포가 없을 때만 통과한다. 오토 스케일링 대상으로 등록돼 있지 않으면 `STATE_UNAVAILABLE` 다. 올린 최대치는 부하가 끝나면 코어가 기본값으로 되돌린다 (아래 "WAS 최대치 복원").
   `ECS_STOP_TASK` 는 실행 중 태스크가 `min-count` (1) 이하이면 `TOO_FEW_RUNNING_TASKS` 로 막는다.
   허용 목록 안이라도 다른 대상이 `asg` 로 가진 ASG 는 `ASG_NOT_ALLOWED` 다. `asg` 가 정해진 대상 (데이터 계층) 은 자기 ASG 만 조정한다. 허용 목록 ASG 의 구성원 재부팅에도 같은 규칙을 적용하고, 어긋나면 `INSTANCE_NOT_ALLOWED` 다 (고정 재부팅 목록에 함께 있어도). 과부하 이벤트에서 ASG 의 desired 를 줄이는 제안은 `SCALE_IN_NOT_ALLOWED` 다.
   축소 이벤트에서는 `NO_ACTION` 과 그 대상 ASG 의 1 → 0 만 허용하고 나머지 (늘리기 · 재부팅 · `PROPOSE_CHANGE` 등) 는 `NOT_SCALE_IN` 이다. 축소 제안이면 축소 규칙을 판단 직후와 실행 직전에 지금 값으로 다시 평가하고, 어긋나면 `SCALE_IN_RULES_NOT_MET` 다.
4. 통과한 L2 는 `DRY_RUN` 모드면 `DRY_RUN` 으로 기록만, `AUTO` 모드면 판단 기록을 `IN_PROGRESS` 로 **저장한 뒤에만** 실행 직전 정책을 한 번 더 검사하고 AWS API (`RegisterScalableTarget` · `StopTask` · `SetDesiredCapacity` · `RebootInstances`) 를 부른다. 실패하면 2회 재시도 후 `EXECUTION_FAILED` (축소 이벤트는 재시도 없이 바로).
5. 실행에 성공하면 `verify-delay` (공통 2분, WAS 는 대상 설정으로 8분 — 오토 스케일링과 스팟 호스트 · WAS 기동을 기다린다) 뒤 이벤트 규칙의 PromQL 을 다시 읽어 `verification` 을 채우고 `EXECUTED` 로 닫는다 (검증 조회가 실패해도 `EXECUTED`, 타임라인에 남긴다). 축소는 노드가 빠지면 축소 규칙의 지표가 사라지므로 대신 과부하 규칙이 임계 이내인지 확인한다. 대상별 `verify-delay` 가 `active-decision-window` 이상이면 기동이 실패한다.

WAS 조치 뒤 검증의 한계:
- 검증하는 8분 동안 이벤트가 열려 있어, 그 사이 새로 넘은 규칙의 알림은 병합만 되고 다시 판단하지 않는다.
- 판단 · 검증 중에 프로세스가 죽으면 `IN_PROGRESS` 기록이 남아 감지 시각부터 `active-decision-window` (기본 15분) 동안 그 대상의 과부하 판단이 막힌다.

### WAS 최대치 복원

`AUTO` 모드에서 5분마다 WAS 상태를 확인해, 코어가 올린 최대치를 LLM 없이 `default-max-count` (기본 4) 로 되돌린다. 아래가 모두 참일 때만 실행한다.

- 현재 최대치가 기본값보다 크고, 원하는 태스크 수와 실행 중 태스크 수가 모두 기본값보다 작다.
- 현재 최대치가 코어가 마지막으로 실행에 성공한 `ECS_SET_MAX` 의 값과 같다. 사람이 바꾼 최대치는 건드리지 않고, 기록이 없으면 복원하지 않는다. 사람이 같은 값으로 다시 설정한 것은 구분하지 못한다.

복원은 이벤트 없이 `DEFAULT_POLICY` · `ECS_SET_MAX` 판단 기록으로 남고, 실패하면 `EXECUTION_FAILED` 로 기록한 뒤 다음 주기에 다시 시도한다.

## ECR 배포 (CD)

`.github/workflows/cd-ecr.yml` 이 `main` push (PR 머지) 와 수동 실행 (Actions 탭의 Run workflow, `workflow_dispatch`) 때 루트 `Dockerfile` 로 이미지를 빌드해 Amazon ECR 에 올린다. TripAdvisor WAS 의 CD 와 같은 모양이다.

- **secret 3개** (저장소 Settings › Secrets): `AWS_ACCESS_KEY_ID` · `AWS_SECRET_ACCESS_KEY` · `AWS_REGION`. 하나라도 비면 첫 단계에서 `::error::` 로 실패한다.
- **리포 이름**: `tripadvisor/infcore`, 태그는 커밋 SHA 와 `latest`. 워크플로는 리포를 만들지 않는다 (미리 있어야 하고 태그 불변성은 MUTABLE).
- **IAM 최소 권한**: `ecr:GetAuthorizationToken` (리소스 `*`) 과 `ecr:BatchCheckLayerAvailability` · `ecr:InitiateLayerUpload` · `ecr:UploadLayerPart` · `ecr:CompleteLayerUpload` · `ecr:PutImage` · `ecr:BatchGetImage` (리소스 `arn:aws:ecr:<region>:<account>:repository/tripadvisor/infcore`).
- **main 에서만 실행된다.** 다른 브랜치에서 수동 실행하면 잡을 건너뛴다. `latest` 는 push 시점에 main head 인 커밋일 때만 갱신된다.
- 이미지는 linux/amd64 로 빌드된다. CD 는 main 의 Verify 를 기다리지 않는다 (PR 단계 통과가 머지 조건).
- ECS 태스크 정의 갱신 · 서비스 재배포는 하지 않는다.
