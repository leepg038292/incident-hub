# 프로젝트 연결 설정 가이드

새 서비스를 incident-hub에 붙일 때 해야 하는 일을 모두 적었습니다. **쓰는 도구의 항목만** 하면 됩니다.

## 0. 먼저 알아야 할 것

1. **정보 수집은 `HUB_AI=claude-cli`를 켜야 동작합니다.** 끄면 알림 접수와 복구 흐름만 돌고, 아래 도구는 하나도 읽지 않습니다.
2. 도구는 **주소(필수 값)를 적은 것만** 켜집니다. 안 적은 도구는 건너뜁니다.
3. 설정을 마치면 **`HUB_CHECK=true`로 한 번 켜서 점검**합니다(6장). 시작 로그의 "켜짐"은 값이 적혔다는 뜻일 뿐, 접속된다는 뜻이 아닙니다.

## 1. 순서

1. hub 공통 설정 (2장)
2. 서비스 등록: `hub.yml` (3장)
3. 대상 서비스 쪽 준비: 계정, 노출, 권한 (4장)
4. 알림 연결: Sentry 또는 `POST /alerts` (5장)
5. 점검 (6장)

## 2. hub 쪽 공통 설정

### 필요한 것

- Java 21, git
- `claude` CLI에 로그인한 상태(`claude auth status`). 지금은 본인 컴퓨터에서 혼자 쓰는 용도입니다.
- hub를 실행하는 폴더의 `hub.yml`. `hub.example.yml`을 복사해 만듭니다.
- 기본 포트 8090(`PORT`), 기록은 `./data`의 H2 파일(`HUB_DB_URL`)

### 환경 변수

| 이름 | 필요한 때 | 비우면 |
|---|---|---|
| `HUB_ALERT_TOKEN` | `POST /alerts`를 쓸 때 | 알림 API가 모두 거절 |
| `HUB_ADMIN_TOKEN` | 조회·승인 API를 쓸 때 | 관리 API가 모두 거절 |
| `HUB_AI=claude-cli` | 수집과 AI 요약 | 수집하지 않음 |
| `HUB_ANALYSIS=true` | 가설 검증까지 | 요약만 함 |
| `SLACK_BOT_TOKEN`, `SLACK_CHANNEL` | Slack 상황판 | Slack 전송 없음 |
| `SLACK_SIGNING_SECRET`, `SLACK_APPROVERS` | 승인 버튼 | 버튼을 눌러도 거절 |

### Slack

1. 앱을 만들고 Bot 권한 `chat:write`를 준 뒤 설치합니다.
2. 상황판 채널에 `/invite @앱이름`을 합니다. 안 하면 `not_in_channel` 오류가 납니다.
3. Interactivity를 켜고 요청 주소를 `<hub 공개 주소>/slack/interactions`로 적습니다.
4. `SLACK_APPROVERS`에는 승인할 사람의 사용자 ID(`U…`)를 쉼표로 적습니다.

### 공개 주소

Slack 버튼과 Sentry 웹훅은 밖에서 hub에 접속해야 합니다. 로컬에서는 터널(cloudflared 등)을 씁니다.
임시 터널은 다시 켤 때마다 주소가 바뀌므로 Slack과 Sentry 설정도 같이 고쳐야 합니다.

### 비밀 값

`hub.yml`에 직접 적지 않고 아래 중 하나로 적습니다.

| 형태 | 필요한 것 |
|---|---|
| `${DB_PASSWORD}` | 환경 변수 |
| `secret-file:/경로` | hub가 읽을 수 있는 파일 |
| `ssm:/경로` | `aws` CLI, `ssm:GetParameter`(SecureString이면 `kms:Decrypt`), `HUB_SECRETS_REGION` |
| `secretsmanager:이름` | `aws` CLI, `secretsmanager:GetSecretValue`. 값 전체를 문자열로 씀(JSON에서 키를 고르지 않음) |

읽지 못하면 경고를 남기고 빈 값이 됩니다. 값을 바꾸면 hub를 다시 켜야 합니다.

## 3. 서비스 등록

### 정보 수집만 (대상 서비스 코드 수정 없음)

    hub:
      services:
        shop:
          connectors:
            logfile: {path: /var/log/shop/app.log}

알림이 오면 정보를 모아 요약하고, 상태는 "사람 필요"(`NEEDS_HUMAN`)가 됩니다.

### 영향 건 조회와 복구까지

    hub:
      services:
        shop:
          base-url: http://localhost:8080        # 뒤에 /ops/incidents/... 가 붙습니다
          token: ${SHOP_TOKEN}
          recoverable: true                      # 조회만 하면 false
          types:
            LOST:
              conditions: [from, to]             # 조회에 필요한 값 이름
              lookback: 1h
          connectors: {}

대상 서비스에는 API를 구현해야 합니다. 요청마다 `Authorization: Bearer <token>`이 옵니다.

| API | 응답 |
|---|---|
| `GET /ops/incidents/affected?type=&from=&to=` | `{"status":"OK","count":2,"ids":["a","b"]}` |
| `POST /ops/incidents/recover` | 2xx. 본문은 `type, conditions, ids, dryRun, requestId` |
| `GET /ops/incidents/verify?type=&from=&to=` | `{"status":"OK","remaining":0}` |

- 판단할 수 없으면 0건이 아니라 `{"status":"UNKNOWN","reason":"…"}`를 돌려줍니다.
- 같은 `requestId`를 두 번 받아도 한 번만 반영해야 합니다.
- `types`를 적었으면 `base-url`이 있어야 합니다.

### 도구 끄기

`disabled: redis,kafka`(서비스), `HUB_DISABLED`(전체), 도구의 `enabled: false`.
안 쓰는 라이브러리를 빌드에서 빼려면 `./gradlew bootJar -Pwithout=kafka,mongodb`. 뺄 수 있는 것은 redis, kafka, mongodb, mariadb, postgres, mysql입니다.

## 4. 도구별 준비

`hub.yml`에서는 `hub.services.<서비스>.connectors` 아래에 적습니다. 아래 SQL의 `hubpw`는 직접 정한 비밀번호로 바꿉니다.
어느 도구를 실제로 확인했는지는 6장 끝에 적었습니다.

### 4-1. 코드

**git** (hub와 같은 컴퓨터의 저장소)

    git: {repo: /path/to/repo, ref: HEAD}

- 커밋된 파일만 읽습니다. 배포한 코드를 보려면 `git fetch` 후 `ref`를 배포 브랜치나 태그로 맞춥니다.
- `.env`, 키 파일, 이름에 secret·credential이 있는 설정 파일은 읽지 않습니다.
- 호출 관계 분석은 Java만 됩니다.

**github**

    github: {repo: owner/name, token: '${GITHUB_TOKEN}'}

- Fine-grained token에 해당 저장소의 `Contents`, `Deployments`, `Actions` 읽기 권한을 줍니다.
- GitHub Enterprise는 `url`에 API 주소를 적습니다.

### 4-2. 로그

**logfile** (hub와 같은 컴퓨터의 파일)

    logfile: {path: /var/log/shop/app.log}

- Spring Boot는 `logging.file.name`으로 파일을 남깁니다. hub를 실행하는 계정에 읽기 권한이 있어야 합니다.
- 한 건은 `[날짜] 시:분:초 … 레벨`로 시작해야 합니다. Spring Boot 기본 형식은 그대로 됩니다.
- **JSON 로그는 지원하지 않습니다.**
- 요청 흐름으로 묶으려면 로그에 32자리 trace ID가 있어야 합니다(Micrometer Tracing). 대상 번호는 `userId=12` 형태로 남깁니다.
- `WARN`이나 `ERROR` 줄이 없으면 흐름 정리 결과가 비어 있습니다.

**loki**

    loki: {url: 'http://loki:3100', query: '{app="shop"}'}

- `query`는 필수입니다. 인증은 `user`/`password` 또는 `token`, 멀티 테넌트는 `tenant`.
- 최근 15분에서 40줄을 읽습니다.

### 4-3. Spring Boot 앱

**대상 앱에 할 일** (actuator, threaddump, prometheus를 쓸 때)

    // build.gradle
    implementation 'org.springframework.boot:spring-boot-starter-actuator'
    runtimeOnly 'io.micrometer:micrometer-registry-prometheus'   // Prometheus를 쓸 때

    # application.yml
    management:
      endpoints.web.exposure.include: health,info,prometheus,threaddump

`threaddump`와 `prometheus`는 내부 정보가 드러나므로 **인증 없이 인터넷에 열지 않습니다.** 관리 포트를 분리하거나 내부망에서만 열고, 인증을 걸었다면 아래 `token` 또는 `user`/`password`를 적습니다.

    actuator:   {url: 'http://localhost:8080/actuator'}
    threaddump: {url: 'http://localhost:8080/actuator/threaddump', app-package: com.example.shop}
    prometheus: {url: 'http://localhost:9090'}

- `app-package`는 필수입니다. 우리 코드의 스택을 골라내는 데 씁니다.
- `prometheus.url`은 앱이 아니라 **Prometheus 서버** 주소입니다. Prometheus가 앱의 `/actuator/prometheus`를 수집해야 합니다.

        scrape_configs:
          - job_name: shop
            metrics_path: /actuator/prometheus
            static_configs: [{targets: ['shop:8080']}]

- 조회 식을 안 적으면 Spring Boot 기본 지표 식을 씁니다. 이 식은 서비스를 구분하지 않으므로, **Prometheus 하나가 여러 앱을 수집하면 `queries`에 `{job="shop"}` 같은 조건을 넣어 직접 적어야 합니다.**
- DB 연결 지표는 HikariCP, 외부 호출 지표는 Spring이 주입한 빌더로 만든 `RestClient`/`WebClient`에서만 나옵니다.

### 4-4. 데이터베이스 (읽기 전용 계정)

**MariaDB**

    CREATE USER 'hub'@'%' IDENTIFIED BY 'hubpw';
    GRANT PROCESS ON *.* TO 'hub'@'%';

    mariadb: {url: 'jdbc:mariadb://호스트:3306/', user: hub, password: '${DB_PASSWORD}'}

**MySQL**

    CREATE USER 'hub'@'%' IDENTIFIED BY 'hubpw';
    GRANT PROCESS ON *.* TO 'hub'@'%';
    GRANT SELECT ON performance_schema.* TO 'hub'@'%';

    mysql: {url: 'jdbc:mysql://호스트:3306/', user: hub, password: '${DB_PASSWORD}'}

- **주소에 DB 이름을 넣지 않습니다.** 넣으면 `Access denied … to database` 오류가 납니다.
- TLS를 끄면(`sslMode=DISABLED`) `Public Key Retrieval is not allowed`가 날 수 있습니다. TLS를 켜 두거나, 내부망에서만 `&allowPublicKeyRetrieval=true`를 붙입니다.

**PostgreSQL** (확인한 버전은 16)

    CREATE ROLE hub LOGIN PASSWORD 'hubpw';
    GRANT pg_monitor TO hub;

    postgres: {url: 'jdbc:postgresql://호스트:5432/shop', user: hub, password: '${DB_PASSWORD}'}

- 주소에 DB 이름이 **필요합니다.**
- 느린 쿼리 누적을 보려면 `shared_preload_libraries = 'pg_stat_statements'`를 설정하고 DB를 재시작한 뒤, 그 DB에서 `CREATE EXTENSION pg_stat_statements;`를 실행합니다. 안 하면 그 항목만 "확인 불가"입니다.

**MongoDB**

    db.getSiblingDB("admin").createUser({user: "hub", pwd: "hubpw", roles: [{role: "clusterMonitor", db: "admin"}]})

    mongodb: {url: 'mongodb://호스트:27017', user: hub, password: '${MONGO_PASSWORD}'}

계정을 `admin`이 아닌 DB에 만들었으면 `auth-database`를 적습니다.

### 4-5. 캐시, 큐, 검색

**Redis** (6 이상 ACL)

    ACL SETUSER hub on >hubpw +ping +info +slowlog|get

    redis: {url: 'redis://호스트:6379', user: hub, password: '${REDIS_PASSWORD}'}

비밀번호만 쓰는 서버는 `user`를 빼고 `password`만 적습니다.

**Kafka**

    kafka: {bootstrap-servers: '호스트:9092'}

- 인증이 있으면 `security-protocol`, `sasl-mechanism`(기본 PLAIN), `user`, `password`, `truststore`, `truststore-password`.
- ACL을 쓰면 `Cluster`, `Group *`, `Topic *`의 `Describe`를 줍니다.

        kafka-acls.sh --bootstrap-server … --command-config admin.properties \
          --add --allow-principal User:hub --operation Describe --cluster
        (--cluster 자리에 --group '*', --topic '*'로 두 번 더)

- 브로커의 `advertised.listeners` 주소에 hub가 접속할 수 있어야 합니다.

**RabbitMQ**

    rabbitmq-plugins enable rabbitmq_management
    rabbitmqctl add_user hub hubpw
    rabbitmqctl set_user_tags hub monitoring
    rabbitmqctl set_permissions -p / hub '^$' '^$' '^$'     # vhost마다

    rabbitmq: {url: 'http://호스트:15672', user: hub, password: '${RABBIT_PASSWORD}'}

주소는 5672가 아니라 **관리 API(15672)** 입니다.

**Elasticsearch**

    POST /_security/role/hub_monitor
    {"cluster":["monitor"],"indices":[{"names":["*"],"privileges":["monitor"]}]}
    POST /_security/user/hub
    {"password":"hubpw123","roles":["hub_monitor"]}

    elasticsearch: {url: 'https://호스트:9200', user: hub, password: '${ES_PASSWORD}'}

API 키를 쓰면 `api-key`를 적습니다.

**TLS 인증서**(확인하지 않음): 사설 인증서를 쓰는 HTTPS 서버는 `keytool -importcert`로 truststore에 넣고 `-Djavax.net.ssl.trustStore=…`로 지정합니다. Kafka는 `truststore` 설정을 쓰고, DB는 드라이버마다 인증서 옵션이 다릅니다(예: PostgreSQL `sslrootcert`).

### 4-6. 서버, 컨테이너, 네트워크

**server** (hub가 돌고 있는 컴퓨터만)

    server: {disks: /}

다른 서버의 CPU·메모리·디스크는 Prometheus(node_exporter)나 `command`로 봐야 합니다. 리눅스에서만 확인했습니다.

**healthcheck**

    healthcheck: {targets: 'http://호스트:8080/actuator/health,tcp://호스트:3306'}

hub에서 그 주소로 나가는 방화벽이 열려 있어야 합니다.

**docker** (hub와 같은 컴퓨터의 컨테이너)

    docker: {containers: 'shop-app,shop-db'}

- hub 실행 계정이 `docker` 명령을 쓸 수 있어야 합니다. **이 권한은 사실상 관리자 권한**이므로 서버에서는 신중히 정합니다.

**kubernetes**

    kubernetes: {namespace: shop}

hub 컴퓨터에 `kubectl`과 kubeconfig가 있어야 하고, 사용량은 metrics-server가 필요합니다. 최소 권한 예시입니다.

    apiVersion: rbac.authorization.k8s.io/v1
    kind: Role
    metadata: {name: hub-read, namespace: shop}
    rules:
      - {apiGroups: [""], resources: [pods, pods/log, events], verbs: [get, list]}
      - {apiGroups: [metrics.k8s.io], resources: [pods], verbs: [get, list]}

이 Role을 `RoleBinding`으로 hub가 쓰는 계정에 연결합니다.

### 4-7. 클라우드, 외부 서비스

**cloudwatch**

    cloudwatch: {log-group: /shop/app, region: ap-northeast-2}

hub 컴퓨터에 `aws` CLI와 자격 증명(가능하면 IAM 역할)이 있어야 합니다. 권한은 `cloudwatch:DescribeAlarms`, `logs:FilterLogEvents`입니다. 알람은 그 리전의 ALARM 상태를 10개까지 봅니다(서비스 구분 없음).

**datadog**

    datadog: {api-key: '${DD_API_KEY}', app-key: '${DD_APP_KEY}', query: 'service:shop status:error'}

- App key 권한: `monitors_read`, `logs_read_data`
- US1이 아니면 `url`을 적습니다(예: `https://api.datadoghq.eu`).

**sentry-issues**

    sentry-issues: {token: '${SENTRY_TOKEN}', org: my-org, project: shop}

토큰에 `event:read` 권한이 필요합니다.

### 4-8. 재현 검증(repro, 선택)

가설을 격리 환경에서 실제로 재현해 보는 단계입니다. 설정이 없는 서비스는 이 단계를 건너뛰고 지금처럼 분석합니다. 켜려면 Docker가 hub와 같은 컴퓨터에 있어야 하고, `git` 연결도 켜져 있어야 합니다. **Java(Gradle이나 Maven) 저장소만** 됩니다.

    repro:
      image: eclipse-temurin:21-jdk                       # 빌드와 테스트를 돌릴 이미지
      prepare: sh gradlew --no-daemon testClasses         # 의존성 내려받기와 빌드. 네트워크가 열린 단계라 모델이 쓴 테스트는 아직 없습니다
      test: sh gradlew --offline --no-daemon test --tests {class} -i   # {class}는 모델이 쓴 테스트 이름으로 바뀝니다
      db-image: mariadb:11                                # DB가 필요한 장애를 재현할 때만. 빈 DB가 호스트 이름 db로 뜹니다
      db-env: {MARIADB_ROOT_PASSWORD: test, MARIADB_DATABASE: test}   # 테스트용 값만. 값은 모델에게 주지 않고 이름만 줍니다
      cache-mount: /root/.gradle                          # 의존성 캐시 위치(다음 시도가 빨라집니다)
      extra-sources: src/main/java/.../entity,src/main/java/.../repository   # 모델이 테스트를 쓰는 데 늘 필요한 소스 경로(쉼표 구분)
      hint: |
        테스트를 어떻게 쓰면 되는지 서비스가 직접 적습니다. 예: 스프링 컨텍스트 없이 new로 만들고, 리포지토리는 Proxy로 대신한다.
      repeat: 3                                           # 같은 가설을 몇 번 재현해 모두 맞아야 인정할지(기본 3)

- `extra-sources`와 `hint`가 재현 성공률을 가장 크게 좌우합니다. 모델이 엔티티 소스가 없다는 이유로 포기하는 일이 가장 흔했습니다.
- 재현에 쓰는 DB 값은 **테스트용으로만** 적습니다. 운영 비밀번호를 넣지 마세요.
- 재현이 돼도 등급은 올라가지 않고 "재현 가능" 메모만 붙습니다. 증상이 같다는 것만으로는 원인을 가릴 수 없기 때문입니다.
- 모델이 쓴 테스트가 저장소의 서비스 코드를 하나도 부르지 않거나, 장애 오류 문구를 문자열로 적으면 코드가 탈락시킵니다.
- 지원하는 DB 증상: MariaDB·MySQL 오류 번호, PostgreSQL·SQL Server·Oracle의 데드락 문구. 그 밖의 DB는 예외 이름으로만 비교합니다.

### 4-9. 목록에 없는 것

    http:
      urls: {payment: 'https://status.example.com/api/v2/status.json'}
      headers: {Authorization: '${STATUS_TOKEN}'}
    command:
      commands:
        nginx: [tail, -n, '20', /var/log/nginx/error.log]

- `command`는 셸 없이 hub 권한으로 실행합니다. 파이프(`|`)는 쓸 수 없고, 하나당 8초, 앞의 20줄만 읽습니다. **읽기 명령만** 적습니다.
- 명령은 hub의 환경 변수를 물려받으므로, 믿을 수 없는 스크립트를 넣지 않습니다.

## 5. 알림 연결

### 직접 보내기

    curl -X POST <hub>/alerts -H "Authorization: Bearer $HUB_ALERT_TOKEN" \
      -H 'Content-Type: application/json' \
      -d '{"service":"shop","type":"LOST","dedupKey":"order-batch","message":"ERROR …"}'

- `service`는 `hub.yml`에 적은 이름이어야 합니다. `service`, `type`, `dedupKey`는 필수이고 `|`를 쓸 수 없습니다.
- 같은 `dedupKey`는 열려 있는 장애 하나로 합쳐집니다.
- `occurredAt`(ISO-8601), `conditions`(예: `{"from":"…","to":"…"}`)는 선택입니다.

### Sentry

1. 대상 앱에 Sentry SDK와 `SENTRY_DSN`을 넣습니다.
2. Sentry에서 Internal Integration을 만들고 Webhook URL을 `<hub 공개 주소>/webhooks/sentry`, `Issue & Event: Read`, Issues의 `Created`, `Unresolved`를 선택합니다.
3. hub에 `SENTRY_CLIENT_SECRET`을 넣습니다. 스택트레이스를 가져오려면 `SENTRY_API_TOKEN`, `SENTRY_ORG`도 넣습니다.
4. 어느 알림을 어느 서비스로 볼지 `hub.yml`에 적습니다. **안 맞는 알림은 버립니다.**

        hub:
          sentry:
            routes:
              - {project: shop, service: shop, type: ERROR}          # project는 slug 또는 ID
              - {project: shop-api, contains: OrderJob, service: shop, type: LOST}

   `hub.yml`에 `routes`를 적으면 기본 목록을 **통째로 바꿉니다.** 여러 프로젝트를 쓰면 모두 적습니다.

5. hub에서 장애를 끝낸 뒤에는 Sentry 이슈도 Resolve해야 다음 발생 때 알림이 옵니다.

## 6. 점검

    HUB_CHECK=true ./gradlew bootRun

시작할 때 켜진 도구를 한 번씩 읽어 `===== 연결 점검: shop =====` 아래에 결과를 출력하고, 마지막 줄에 "확인 불가" 건수를 알려 줍니다. 원인은 바로 위의 `WARN` 로그에 나옵니다. 확인이 끝나면 `HUB_CHECK`를 빼고 다시 켭니다.

| 증상 | 확인할 것 |
|---|---|
| 도구가 결과에 없음 | 필수 값 이름의 오타, `disabled` 설정, `-Pwithout`으로 뺀 빌드 |
| `확인 불가 (시간 초과)` | 방화벽, 주소, 포트 |
| `Access denied`, `401`, `403` | 4장의 권한, 비밀 값이 빈 값으로 읽히지 않았는지 |
| `PKIX path building failed` | TLS 인증서를 truststore에 추가 |
| 항목이 "없음", "0" | 읽기는 됐고 그 순간 해당하는 것이 없음 |

점검이 통과해도 **항목이 모두 보인다는 보장은 아닙니다.** 권한이 모자라면 오류 없이 일부만 보이는 도구가 있습니다.

### 이 문서에서 직접 확인한 범위

| 확인 방법 | 대상 |
|---|---|
| 실제 서버 + 위의 읽기 전용 권한으로 접속 (TLS 없음) | PostgreSQL 16, MySQL 8.4, MariaDB 11, MongoDB 7, Redis 7, RabbitMQ 3, Kafka 3.9(SASL PLAIN + ACL), Elasticsearch 8.15 |
| 실제 환경, 관리자 권한 | Loki, Docker, server(리눅스), healthcheck |
| 흉내 낸 서버·명령으로만 | CloudWatch, Kubernetes, GitHub, Datadog, sentry-issues, actuator, http, SSM·Secrets Manager |
| 확인하지 않음 | TLS 접속, Kubernetes RBAC와 IAM·토큰 권한 이름, 관리형 서비스(RDS, ElastiCache 등), 잠금이 걸린 상황에서 최소 권한 계정에 모두 보이는지 |

권한 이름을 적었지만 "흉내"나 "확인하지 않음"인 항목은 처음 연결할 때 `HUB_CHECK=true`로 확인해야 합니다.
