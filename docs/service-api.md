# 대상 서비스 연결 규약 (초안)

셋 다 없어도 연결할 수 있습니다. 구현한 만큼만 기능이 켜집니다.
모든 요청은 인증이 필요하고, 실행 기록을 남깁니다.

## 1. 영향 건 조회 (조회만)

GET /ops/incidents/affected?type={장애유형}&from={시각}&to={시각}

    { "type": "duplicate", "count": 2, "ids": ["a", "b"], "checkedAt": "..." }

## 2. 재처리

POST /ops/incidents/recover

    { "type": "duplicate", "ids": ["a", "b"], "dryRun": true, "requestId": "..." }

- `dryRun=true`면 바뀔 내용만 돌려줍니다.
- 같은 `requestId`는 한 번만 실행합니다.
- 사람이 승인한 요청만 `dryRun=false`로 보냅니다.

## 3. 재확인

GET /ops/incidents/verify?type={장애유형}&from={시각}&to={시각}

    { "remaining": 0, "checkedAt": "..." }

판정할 수 없으면 0으로 답하지 않고 오류를 돌려줍니다.
