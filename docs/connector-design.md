# 연결 도구 설계

2026-12-14. 1단계(틀과 기존 수집기 이전)를 만들었다. 목표: **hub 코드를 고치지 않고, 설정값만 채워 다른 프로젝트에서 돌린다.**

## 켜지는 규칙

| 설정 상태 | 동작 |
|---|---|
| 주소와 필요한 값을 채움 | 켜짐 |
| 주소가 비어 있음 | 꺼짐 (근거에 "설정 안 됨"이라고 적는 것은 아직 안 함) |
| 주소는 있는데 필요한 값이 빠짐 | 시작할 때 어떤 값이 빠졌는지 경고한다 |
| 켜졌는데 읽기 실패나 시간 초과 | "확인 불가". 다른 도구는 계속 돈다 |
| `enabled: false` | 값이 있어도 끈다 |

API 키와 비밀번호는 환경 변수로만 받는다. 설정 파일, 로그, AI 입력, 상황판에 남기지 않는다.
hub는 시작할 때 서비스별로 켜진 도구와 꺼진 도구를 한 번 출력한다.

## 연결 도구 하나의 모양

실제 코드는 `io.incidenthub.connector.Connector`에 있다.

| 메서드 | 내용 |
|---|---|
| `id`, `requiredSettings` | 이름과 필요한 설정(첫 번째가 주소) |
| `source` | AI가 인용할 때의 출처 이름. 근거 글을 만들지 않으면 비움 |
| `timeout`, `maxLength` | 기다리는 시간, 저장 길이 |
| `onAlert` / `onAnalysis` / `tick` | 알림 직후 / 분석할 때 / 평소 5초마다 |

켜진 도구는 동시에 돌고, 시간을 넘기거나 실패하면 "확인 불가"가 되며 나머지는 남는다.
git과 로그 파일은 글을 미리 만들지 않으므로 설정만 이 틀을 쓰고, 읽기는 전처럼 분석 코드가 한다.

AI가 인용할 수 있는 출처 목록은 켜진 도구의 `source`에서 만든다. 도구를 더해도 판정 양식을 고치지 않는다. 도구 글은 합쳐 10,000자까지만 넣고, 긴 글부터 줄인다.
남은 것:
AI가 요청하는 도구(`tools`)와 승인 항목은 아직 틀에 없다.

## 설정 예시

```yaml
hub:
  services:
    waytoearth:
      connectors:
        git:        { repo: ${WTE_REPO:} }
        logfile:    { path: ${WTE_LOG:} }
        prometheus: { url: ${WTE_PROMETHEUS:} }
        threaddump: { url: ${WTE_THREADDUMP:}, app-package: com.waytoearth }
        mariadb:    { url: ${WTE_DB_URL:}, user: ${WTE_DB_USER:}, password: ${WTE_DB_PASSWORD:} }
        redis:      { url: ${WTE_REDIS_URL:} }
        cloudwatch: { region: ${WTE_AWS_REGION:}, log-group: ${WTE_AWS_LOG_GROUP:} }
```

로컬과 AWS는 따로 만드는 것이 아니라 **어떤 값을 채우느냐**로 갈린다.
로컬은 logfile, AWS는 cloudwatch를 채운다. AWS 권한은 키를 적지 않고 AWS의 기본 인증(역할, 프로필)을 쓴다.

## 도구 목록

| 도구 | 상태 |
|---|---|
| git, logfile, prometheus, threaddump, mariadb | 이 틀로 옮김 |
| sentry | 서비스별 도구가 아니라 알림을 받는 쪽이라 `hub.sentry`에 그대로 둠 |
| redis, docker | 구현 |
| postgres, mysql, elasticsearch, rabbitmq, kafka, loki, actuator, server, healthcheck, kubernetes, cloudwatch, github, http, command | 구현 (확인 범위는 README) |
| 서비스용 라이브러리 | 새로 만든다 |
| HolmesGPT | 비교해 보고 결정. API 키 필요 |

AI도 설정으로 고른다. 기본은 지금처럼 Claude 로그인, API 키를 채우면 API 사용(새로 만들어야 함).

## 만드는 순서

1. (끝남) 틀과 동시 실행, 시간 제한. 지금 있는 5개를 옮긴다. 녹화한 장애에서 **수집 결과가 옮기기 전과 같은지** 확인한다.
2. 가리기 수정, 기존 빈틈(데드락, 느린 장애 로그, 긴 SQL, 지표 감소, 잠금 주인)
3. redis, 라이브러리, docker
4. cloudwatch
5. 두 번째 서비스("내 맘대로 캠페인")에 설정만으로 붙이기

## 설정만으로 안 되는 것

- 복구 방법(영향 조회, 재처리, 확인)은 서비스마다 작성해야 한다.
- 앱 안의 정보는 라이브러리를 넣어야 하고, Spring Boot만 지원한다.
- Prometheus 같은 수집 서버는 따로 떠 있어야 한다.
