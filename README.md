# incident-hub

장애가 났을 때 영향 건 파악, 상황 공유, 복구 확인을 돕는 공용 레포입니다.

## 흐름

알림 접수(중복 제거) → 영향 건 조회 → Slack 상황판 → 사람이 원인을 멈춤 → 승인 후 복구 → 재확인 → 기록

설계는 [docs/pipeline-design.md](docs/pipeline-design.md), 대상 서비스와의 연결 규약은 [docs/service-api.md](docs/service-api.md)에 있습니다.
이 레포는 대상 서비스의 테이블이나 Redis 키를 알지 않습니다.

## 연결 도구

`hub.services.<서비스>.connectors.<도구>`에 첫 번째 값을 채우면 켜집니다. 모두 읽기만 합니다.

| 분류 | 도구 | 설정 | 읽는 것 | 확인한 곳 |
|---|---|---|---|---|
| 코드 | git | repo, ref | 코드, 변경, 호출·테이블 연결 | 실제 저장소 |
| 로그 | logfile | path | 요청 흐름, 주변 에러 | 실제 로그 파일 |
| | loki | url, query, user, password | 최근 15분 로그 | 컨테이너 |
| JVM | threaddump | url, app-package | 멈춘 스레드 | 실제 앱 |
| 지표 | prometheus | url, queries | 평소 대비 변화 | 녹화한 값 |
| 앱 | actuator | url | health, info | 흉내 서버 |
| DB | mariadb | url, user, password | 잠금, 트랜잭션, 데드락 | 실제 DB |
| | postgres | url, user, password | 접속 수, 잠금, 긴 쿼리, 데드락 수 | 컨테이너 |
| | mysql | url, user, password | 접속 수, 잠금, 긴 쿼리 | 컨테이너 |
| 캐시 | redis | url | 메모리, 접속, 느린 명령 | 컨테이너 |
| 메시지 큐 | kafka | bootstrap-servers | 소비자 그룹별 밀린 수 | 컨테이너 |
| 에러 | sentry-issues | token, org, project | 24시간 이슈의 빈도, 영향 사용자 | **흉내 서버만** |
| DB | mongodb | url, user, password | 접속, 메모리, 긴 작업 | 컨테이너 |
| 클라우드 | datadog | api-key, app-key, url, query | 울리는 모니터, 에러 로그 | **흉내 서버만** |
| 메시지 큐 | rabbitmq | url, user, password | 큐별 쌓인 수, 소비자 | 컨테이너 |
| 검색 | elasticsearch | url, user, password | 클러스터 상태, 노드 | 컨테이너 |
| 서버 | server | disks | CPU, 메모리, 디스크 (hub가 도는 컴퓨터) | 리눅스 |
| 네트워크 | healthcheck | targets | 접속, 응답 코드, 인증서 만료 | 로컬 (인증서는 미확인) |
| 컨테이너 | docker | containers | 상태, 재시작, OOM, 에러 로그 | 실제 docker |
| | kubernetes | namespace | 파드, 경고 이벤트 | **흉내 명령만** |
| 클라우드 | cloudwatch | log-group, region | 알람, 에러 로그 (aws 명령) | **흉내 명령만** |
| 배포·변경 | github | repo, token | 커밋, 배포 기록, 워크플로 | **흉내 서버만** |
| 범용 | http | urls, headers | 적은 주소의 응답 | 흉내 서버 |
| | command | commands | 적은 명령의 출력 | 로컬 명령 |

### 설정 파일

```bash
cp hub.example.yml hub.yml   # 쓰는 것만 주석을 풀어 채운다
java -jar build/libs/incident-hub-*.jar   # hub.yml이 있는 폴더에서 실행
```

다른 위치의 파일은 `SPRING_CONFIG_ADDITIONAL_LOCATION=file:/path/hub.yml`로 지정합니다. 빌드에서 뺄 라이브러리는 `gradle.properties`에 `without=kafka,mongodb`로 적어 둘 수 있습니다.

### 켜고 끄기

- 첫 번째 설정 값을 비우면 꺼집니다.
- 값이 있어도 끄기: `hub.services.<서비스>.disabled: redis,kafka` (환경 변수 `WAYTOEARTH_DISABLED`), 모든 서비스는 `HUB_DISABLED`, 도구 하나는 `connectors.<도구>.enabled: false`
- hub를 시작할 때 서비스별로 켜짐, 꺼짐, 설정 부족, 끔을 로그로 출력합니다.

### 비밀번호와 키

환경 변수에 값을 직접 넣거나, 값 대신 아래처럼 적으면 시작할 때 읽어 옵니다. 모든 설정(Slack 토큰 포함)에 적용됩니다.

| 적는 값 | 읽는 곳 |
|---|---|
| `ssm:/shop/db-password` | AWS SSM Parameter Store |
| `secretsmanager:shop/db` | AWS Secrets Manager (값 전체를 문자열로. JSON 안의 항목 고르기는 안 됨) |
| `secret-file:/run/secrets/db` | 파일 (Docker, Kubernetes secret) |

AWS 인증은 aws 명령의 기본 방식(역할, 프로필)을 쓰고 지역은 `HUB_SECRETS_REGION`입니다. 읽지 못하면 경고를 남기고 빈 값이 됩니다. 값이 바뀌면 hub를 다시 켜야 합니다.

인증 설정: threaddump, prometheus, actuator, loki는 `token` 또는 `user`·`password`, elasticsearch는 `api-key`도 됩니다. kafka는 `security-protocol`, `sasl-mechanism`, `user`, `password`, `truststore`, `truststore-password`를 씁니다.

### 안 쓰는 라이브러리 빼고 빌드하기

```bash
./gradlew bootJar -Pwithout=kafka,mongodb   # 고른 것만 빼기
./gradlew bootJar -Pwithout=all             # 아래를 전부 빼기
```

뺄 수 있는 것: `redis`, `kafka`, `mongodb`, `mariadb`, `postgres`, `mysql`. 나머지 도구는 별도 라이브러리가 없습니다(HTTP 조회나 명령 실행). 뺀 도구에 설정이 있으면 시작할 때 경고합니다.

`command`는 설정 파일에 적은 명령을 hub 계정 권한으로 실행합니다. 읽기 명령만 적고, 설정 파일을 고칠 수 있는 사람을 제한해야 합니다.

```yaml
connectors:
  http:
    urls: {결제상태: 'https://status.example.com/api/v2/status.json'}
    headers: {Authorization: '${STATUS_TOKEN:}'}
  command:
    commands:
      nginx: [tail, -n, '20', /var/log/nginx/error.log]
```

## 현재 상태

| 항목 | 상태 |
|---|---|
| 접수, 중복 제거, 영향 건 조회, 상황판, 승인, 복구, 확인, 기록 초안 | 구현 |
| 웨이투어스 연결 | 로컬에서 처음부터 끝까지 확인. 웨이투어스 쪽 API는 `feat/incident-ops-api` 브랜치(미병합) |
| 실제 Slack 워크스페이스 | 상황판 메시지와 승인 버튼으로 복구까지 확인 (임시 터널 사용) |
| Sentry 알림 연동 | 실제 Sentry 계정에서 확인. 새 이슈 → 웹훅 → 조회 → Slack 승인 → 복구 → DB 반영 (로컬 환경, 터널 사용) |
| AI 에러 요약, 원인 후보 | 본인 컴퓨터의 Claude Code 로그인으로 호출(선택). 사고 케이스 3개를 haiku로 한 번씩 확인 |
| AI 기록 요약 | 없음 |
| 사고 케이스 (`cases/`) | 웨이투어스 3개. 로컬에서 재현하고 영향 조회 ID를 DB와 대조 |
| 3단계 원인 분석 | 구현(선택, 기본 꺼짐). 사고 케이스 3개에서는 1회 호출보다 낫지 않았음 ([비교](cases/waytoearth/private/results.md)) |
| 요청 추적 ID | Micrometer Tracing. 웨이투어스 `feat/request-id` 브랜치(미병합) |
| 로그 흐름, 코드 연결 | 구현. 3개 케이스 비교에서 로그 흐름은 1회 호출 요약에 효과가 있었고, 코드 연결은 효과를 확인하지 못함 |
| Prometheus 지표 | 구현. 녹화한 장애 2개로 확인. 웨이투어스는 dev에서만 노출 |
| DB 상태(잠금 대기) | 구현. 알림 직후 한 번 조회. MariaDB에서만 확인 |
| Redis 상태, 느린 명령 | 구현. 컨테이너로 띄운 Redis에서 확인 |
| 컨테이너 상태, 사용량, 에러 로그 | 구현. 이 컴퓨터의 docker에서 확인 |
| Sentry 스택트레이스 조회 | 구현, 실제 계정에서는 아직 확인 전 |

새 프로젝트를 붙일 때 해야 하는 일은 [docs/setup-guide.md](docs/setup-guide.md)에 있습니다.

## 실행

Java 21이 필요합니다.

서비스 설정은 공용 코드에 없습니다. 실행하는 폴더에 `hub.yml`을 두고 서비스를 적습니다. 새 서비스는 `hub.example.yml`을 복사해 시작하고, 첫 대상 서비스(WayToEarth)의 완성형 예는 `examples/waytoearth/hub.yml`입니다(`cp examples/waytoearth/hub.yml hub.yml`).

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

## 원인 분석 (선택)

`HUB_AI=claude-cli`와 `HUB_ANALYSIS=true`를 주면 요약 뒤에 가설 검증을 돌립니다.

가설 2~3개와 반박 조건 → 증거 조회(코드 검색·읽기, 최근 diff, 로그, 호출 관계, 테이블) → 가설별 판정 → 근거가 부족하면 다시 조회(최대 2번) → 인용 확인

| 환경 변수 | 용도 |
|---|---|
| `HUB_ANALYSIS` | 기본 `false`. 장애 1건에 모델을 최대 12번 호출 |
| `WAYTOEARTH_REF` | 분석에 읽을 커밋(기본 `HEAD`). 장애에 릴리스 정보가 있으면 그것을 우선 |
| `WAYTOEARTH_REPO` | 대상 서비스의 git 저장소 경로. 커밋된 파일만 읽음 |
| `WAYTOEARTH_LOG` | 대상 서비스의 로그 파일 |
| `WAYTOEARTH_THREADDUMP` | 대상 서비스의 `/actuator/threaddump` 주소. 없으면 스레드 덤프를 보지 않음. 웨이투어스는 dev에서만 노출 |
| `WAYTOEARTH_PROMETHEUS` | 대상 서비스를 수집하는 Prometheus 주소. 없으면 지표를 보지 않음. 조회 식은 서비스에 적지 않으면 `application.yml`의 기본 식(Spring Boot 지표 이름) |
| `WAYTOEARTH_DB_URL`, `_USER`, `_PASSWORD` | 대상 서비스 DB의 읽기 전용 계정(PROCESS 권한). 주소는 `jdbc:mariadb://호스트:포트/`처럼 DB 이름 없이. 없으면 DB 상태를 보지 않음 |
| `WAYTOEARTH_REDIS` | 대상 서비스의 Redis 주소 `redis://[:비밀번호@]호스트:포트`. 없으면 보지 않음. 값은 읽지 않고 상태와 느린 명령만 |
| `WAYTOEARTH_CONTAINERS` | 볼 컨테이너 이름(쉼표 구분). hub와 같은 컴퓨터의 docker만. 없으면 보지 않음 |
| `HUB_LOG_FLOW` | 기본 `true`. 로그를 요청 흐름, 같은 대상의 기록, 앞뒤 에러로 정리 |
| `HUB_CODE_GRAPH` | 기본 `true`. 코드의 호출 관계와 테이블 연결을 근거에 추가 |
| `SENTRY_API_TOKEN`, `SENTRY_ORG` | 있으면 스택트레이스를 가져옴 (`Issue & Event: Read`) |

- 등급은 모델이 아니라 코드가 정합니다. 인용한 줄이 실제로 없으면 미확정입니다.
- 인용 확인은 근거가 있는지만 봅니다. 추론이 맞는지는 사람이 판단합니다.
- DB의 행과 권한은 조회하지 않습니다.
- 저장소의 코드와 로그 일부가 모델에 전달됩니다. 이메일과 토큰 형태는 가립니다.
- 중간 상태는 메모리에만 있어, hub를 다시 켜면 이어서 하지 않습니다.

## Sentry 연결

1. Sentry → Settings → Integrations → Custom Integrations에서 Internal Integration을 만듭니다. Webhook URL은 `<hub 주소>/webhooks/sentry`입니다.
   - Permissions의 `Issue & Event`를 `Read`로 바꿉니다. 기본값 `No Access`에서는 Webhooks 체크박스가 꺼져 있고 알림이 오지 않습니다.
   - Webhooks의 Issues에서 `Created`, `Unresolved`를 선택하고 저장합니다.
2. Client Secret을 `SENTRY_CLIENT_SECRET`, 프로젝트 slug를 `SENTRY_PROJECT`에 넣습니다.
3. 대상 서비스에는 `SENTRY_DSN`을 넣습니다.

어떤 오류를 어떤 장애 유형으로 볼지는 `hub.yml`의 `hub.sentry.routes`에 적습니다(예: `examples/waytoearth/hub.yml`).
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

조사에 읽는 곳은 `hub.services.<서비스>.connectors`에 적습니다. 주소를 채운 것만 켜지고, 시작할 때 켜진 것과 꺼진 것이 로그에 남습니다. 자세한 것은 `docs/connector-design.md`.

`hub.yml`의 `hub.services`에 주소, 장애 유형, 조회 조건을 적고, 서비스는 규약의 API를 구현합니다.
