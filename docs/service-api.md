# 대상 서비스 연결 규약 (초안)

hub는 서비스에 세 가지만 묻습니다. 피해 본 건이 무엇인지, 이 목록을 고쳐 달라, 다 고쳐졌는지입니다.
어떻게 찾고 고치는지는 각 서비스가 정합니다.

셋 다 없어도 연결할 수 있습니다. 구현한 만큼만 기능이 켜집니다.
모든 요청은 인증이 필요하고, 실행 기록을 남깁니다.

## 조회 조건

조회에 필요한 값은 서비스마다 다릅니다. 어떤 서비스는 시간 범위가, 어떤 서비스는 대상 번호가 필요합니다.
그래서 규약은 조건을 정하지 않고, hub 설정에 서비스와 장애 유형별로 필요한 조건 이름을 등록합니다.

    services:
      sample-a:
        baseUrl: http://localhost:8081
        incidentTypes:
          LOST:
            conditions: [from, to]
      sample-b:
        baseUrl: http://localhost:8082
        incidentTypes:
          LOST:
            conditions: [targetId]

- hub는 조건 값을 알림에서 읽고, 없으면 Slack에서 사람에게 입력받습니다.
- hub는 조건의 뜻을 해석하지 않고 그대로 넘깁니다.
- `ids`는 서비스가 정한 문자열입니다. hub는 저장하고 그대로 돌려보냅니다.

## 1. 영향 건 조회 (조회만)

GET /ops/incidents/affected?type={장애유형}&{조건}

    { "status": "OK", "count": 2, "ids": ["a", "b"], "checkedAt": "..." }

## 2. 재처리

POST /ops/incidents/recover

    { "type": "LOST", "conditions": { "targetId": "12" }, "ids": ["a", "b"],
      "dryRun": true, "requestId": "..." }

- `dryRun=true`면 바뀔 내용만 돌려줍니다.
- 같은 `requestId`는 한 번만 실행합니다. 두 번 받아도 결과가 두 번 반영되지 않아야 합니다.
- 사람이 승인한 요청만 `dryRun=false`로 보냅니다.

## 3. 재확인

GET /ops/incidents/verify?type={장애유형}&{조건}

    { "status": "OK", "remaining": 0, "checkedAt": "..." }

## 판정 불가

서비스가 아직 판단할 수 없으면(예: 처리 중인 건이 남아 있음) 0건으로 답하지 않습니다.

    { "status": "UNKNOWN", "reason": "처리 대기 중인 건이 있음", "checkedAt": "..." }

hub는 `UNKNOWN`을 "확인 불가"로 표시하고 장애를 닫지 않습니다.
