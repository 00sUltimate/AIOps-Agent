# AIOps-Agent

Endless Trip AIOps AI Core. 리소스 지표 · MongoDB 로그 · 정책 임계값으로 이상을 감지하면 멀티턴 에이전트 (OpenAI 호환 게이트웨이) 가 최적화 조치를 판단 · 실행하고, 판단 기록을 읽기 전용 콘솔로 보여 준다.

## 실행 방법

JDK 27 이 필요하다.

```bash
export AIOPS_CONSOLE_PASSWORD='<콘솔 비밀번호>'   # 필수. 비어 있으면 기동 실패
./mvnw spring-boot:run
./mvnw verify                                       # 테스트 (MongoDB 불필요)
```

`/actuator/health` 만 인증 없이 열려 있고, 나머지 경로는 HTTP Basic 인증이 필요하다.

| 환경변수 | 필수 | 기본값 | 설명 |
|---|---|---|---|
| `AIOPS_CONSOLE_PASSWORD` | 예 | 없음 | 운영자 콘솔 비밀번호 |
| `AIOPS_CONSOLE_USERNAME` | 아니오 | `admin` | 운영자 콘솔 계정 |
| `AIOPS_MONGODB_URI` | 아니오 | `mongodb://localhost:27017/aiops` | MongoDB 접속 URI |
