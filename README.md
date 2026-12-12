# incident-hub

장애가 났을 때 영향 건 파악, 상황 공유, 복구 확인을 돕는 공용 레포입니다.

## 흐름

알림 접수(중복 제거) → 영향 건 조회 → Slack 상황판 → 사람이 원인을 멈춤 → 승인 후 복구 → 재확인 → 기록

설계는 [docs/pipeline-design.md](docs/pipeline-design.md), 대상 서비스와의 연결 규약은 [docs/service-api.md](docs/service-api.md)에 있습니다.
이 레포는 대상 서비스의 테이블이나 Redis 키를 알지 않습니다.

## 현재 상태

| 항목 | 상태 |
|---|---|
| 접수, 중복 제거, 영향 건 조회, 상황판, 승인, 복구, 확인, 기록 초안 | 구현, 테스트 9개(AI 요약 2개 포함) |
| 웨이투어스 연결 | 로컬에서 처음부터 끝까지 확인. 웨이투어스 쪽 API는 `feat/incident-ops-api` 브랜치(미병합) |
| 실제 Slack 워크스페이스 | 상황판 메시지와 승인 버튼으로 복구까지 확인 (임시 터널 사용) |
| Sentry 알림 연동 | 실제 Sentry 계정에서 확인. 새 이슈 → 웹훅 → 조회 → Slack 승인 → 복구 → DB 반영 (로컬 환경, 터널 사용) |
| AI 에러 요약, 원인 후보 | 본인 컴퓨터의 Claude Code 로그인으로 호출(선택). 사고 케이스 3개를 haiku로 한 번씩 확인 |
| AI 기록 요약 | 없음 |
| 사고 케이스 (`cases/`) | 웨이투어스 3개. 로컬에서 재현하고 영향 조회 ID를 DB와 대조 |
| 3단계 원인 분석 | 시작 전 |

## 실행

Java 21이 필요합니다.

    HUB_ALERT_TOKEN=... HUB_ADMIN_TOKEN=... WAYTOEARTH_TOKEN=... ./gradlew bootRun

| 환경 변수 | 용도 |
|---|---|
| `HUB_ALERT_TOKEN` | 알림을 보내는 쪽의 토큰 |
| `HUB_ADMIN_TOKEN` | 관리 API 토큰 |
| `WAYTOEARTH_BASE_URL`, `WAYTOEARTH_TOKEN` | 대상 서비스 주소(기본 `http://localhost:8080/v1/admin`)와 토큰 |
| `SLACK_BOT_TOKEN`, `SLACK_CHANNEL` | 없으면 Slack 전송을 하지 않음 |
| `SLACK_SIGNING_SECRET`, `SLACK_APPROVERS` | 승인 버튼 확인, 승인할 수 있는 Slack 사용자 ID |
| `HUB_DB_URL` | 기본은 `./data`의 H2 파일 |

Slack 앱의 Interactivity 요청 주소는 `/slack/interactions`입니다.

Slack 연결만 확인할 때는 `./scripts/slack-test.sh`를 실행합니다.

## AI 요약 (선택, 혼자 쓸 때)

`HUB_AI=claude-cli`를 주면 장애마다 `claude -p`를 한 번 호출해 상황판에 요약과 원인 후보(추정)를 붙입니다.
API 키 없이 이 컴퓨터에 로그인된 Claude 구독 한도를 씁니다. `claude auth status`가 로그인 상태여야 합니다.

| 환경 변수 | 용도 |
|---|---|
| `HUB_AI` | 비우면 AI를 쓰지 않음(기본) |
| `HUB_AI_MODEL` | 기본 `haiku` |

- 본인 컴퓨터에서 혼자 돌려 보는 용도입니다. 서버에 올리거나 여럿이 쓰려면 API 키를 쓰는 `Summarizer` 구현으로 바꿔야 합니다.
- 오류 로그는 믿을 수 없는 입력이라, 도구와 사용자 설정을 끄고 빈 폴더에서 hub의 비밀 값 없이 실행합니다. 보내기 전에 이메일과 토큰 형태는 가립니다.
- 호출이 실패하거나 60초를 넘기면 AI 칸만 비우고 다시 시도하지 않습니다.
- 지금 Sentry 웹훅으로는 제목, 위치, 링크만 들어옵니다. 스택트레이스가 없어서 Sentry에서 온 장애의 원인 후보는 사고 케이스 로그로 확인한 것보다 빈약할 수 있습니다.

## Sentry 연결

1. Sentry → Settings → Integrations → Custom Integrations에서 Internal Integration을 만듭니다. Webhook URL은 `<hub 주소>/webhooks/sentry`입니다.
   - Permissions의 `Issue & Event`를 `Read`로 바꿉니다. 기본값 `No Access`에서는 Webhooks 체크박스가 꺼져 있고 알림이 오지 않습니다.
   - Webhooks의 Issues에서 `Created`, `Unresolved`를 선택하고 저장합니다.
2. Client Secret을 `SENTRY_CLIENT_SECRET`, 프로젝트 slug를 `SENTRY_PROJECT`에 넣습니다.
3. 대상 서비스에는 `SENTRY_DSN`을 넣습니다.

어떤 오류를 어떤 장애 유형으로 볼지는 `application.yml`의 `hub.sentry.routes`에 적습니다.
`issue` 웹훅은 새 이슈가 생기거나 다시 열릴 때만 옵니다. 다시 일어나는 장애를 받으려면 hub에서 끝낸 뒤 Sentry 이슈도 Resolve해야 합니다.

## API

    POST /alerts                    {"service":"waytoearth","type":"LOST","dedupKey":"crew-stat","message":"..."}
    GET  /api/incidents/{id}
    POST /api/incidents/{id}/approve?snapshotVersion=1
    POST /api/incidents/{id}/close
    GET  /api/incidents/{id}/report

모두 `Authorization: Bearer <토큰>`이 필요합니다.
`from`, `to` 조건은 알림이 주지 않으면 첫 알림 1시간 전부터 마지막 알림까지로 채웁니다.

## 서비스 추가

`application.yml`의 `hub.services`에 주소, 장애 유형, 조회 조건을 적고, 서비스는 규약의 API를 구현합니다.
