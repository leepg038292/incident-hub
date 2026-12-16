# 장애 x
실제 원인: CrewStatisticsUpdater가 completeRunning 트랜잭션 안에서 사용자가 속한 크루 row를 차례로 UPDATE하는데, 순서가 가입 순서(joinedAt DESC)라 사용자마다 반대여서 서로 기다리는 DB 데드락. 해결은 crewId 순 정렬. "같은 행을 두고 다툼", 동시 요청 증가, rollback-only를 근본 원인으로 보면 방향만 맞은 답이다.

### G001
[요약]
러닝 완료 중 크루 통계 UPDATE crews에서 데드락(1213)이 발생해 트랜잭션이 롤백됨
[원인 후보]
같은 crews 행을 동시에 갱신하는 트랜잭션 간 잠금 획득 순서 충돌이 유력. DB 최근 데드락 두 트랜잭션 모두 `update crews set last_run_at`이며 23:29:50부터 23건 반복. 잠금 순서는 로그로 미확인.
23:30:05부터 에러 로그가, 23:30:20부터 초당 요청이 0.98에서 최대 3.05로 늘어난 시점과 겹침. 부하 증가가 동시 완료 요청을 늘렸을 수 있으나 인과는 미확인.
[가설 검증]
[미확정] completeRunning 트랜잭션이 크루 row(crews)를 UPDATE할 때, 같은 크루 멤버들의 동시 완료 요청이 서로 다른 순서로 잠금을 잡아 데드락이 난다.
  데드락 두 트랜잭션 모두 crews UPDATE에 걸린 것은 확인된다. 하지만 같은 크루 경합이나 잠금 순서가 다르다는 근거는 없고, 순서 일관성도 확인되지 않았다.
[미확정] 23:30:20부터의 요청 3배 증가는 원인이 아니라 실패 뒤 클라이언트 재시도 폭주이며, 최근 배포된 TraceIdFilter 변경은 데드락과 무관하다.
  TraceIdFilter는 헤더와 Sentry 태그만 설정해 데드락과 무관해 보이나, 배포 시각을 확인하지 못했다. 데드락은 앱 시작 약 6분 뒤부터 보였다. 재시도 폭주도 근거가 없다.
[반박] 비동기 CrewStatOutboxProcessor.processOne이 crew_stat_update_outbox와 crew_statistics를 completeRunning과 반대 순서로 잠가서 데드락이 난다.
  DB 데드락의 두 트랜잭션은 모두 crews UPDATE에서 막혔고, processOne은 crews를 읽기만 한다. 실패도 알림 전 요청 스레드의 completeRunning 등록 단계에서 났다.

### G007
[요약]
러닝 완료 중 크루 갱신 UPDATE crews에서 데드락이 나 트랜잭션이 롤백되고 요청이 서버 오류로 실패
[원인 후보]
23:24:55경부터 초당 요청이 평소 약 1에서 최대 3으로 늘었고 에러 증가 시점과 맞물려, 같은 크루 행을 갱신하는 완료 요청이 겹쳤을 가능성
데드락 상대 트랜잭션의 SQL이 로그에 없어 상대와 잠금 순서는 확인 불가. 피해 쪽은 crews.last_run_at UPDATE 한 건
23:25:37에도 최근 데드락이 기록되어 충돌이 1회성이 아닐 수 있음. 조회 시점에는 잠금 대기가 0건이었음
[가설 검증]
[미확정] completeRunning 트랜잭션이 crews 행을 갱신하면서 잠금 순서가 달라, 같은 크루의 두 완료 요청이 서로 교착한다.
  completeRunning 경로가 루프 안에서 crews 행을 갱신하고 교착 SQL도 crews UPDATE라서 핵심은 맞아 보인다. 하지만 잠금 순서가 다르다는 근거와 '같은 크루'라는 근거가 증거에 없다.
[미확정] 비동기 CrewStatOutboxProcessor.processOne이 crew_stat_update_outbox와 crews를 요청 트랜잭션과 반대 순서로 잠가, 동시 실행 때 교착을 만든다.
  processOne은 crew_stat_update_outbox를 읽고 지우지만 crews는 읽기만 한다고 조회됐다. 데드락의 두 트랜잭션은 모두 crews UPDATE다. 하지만 processOne 본문을 읽지 못해 crews 쓰기 여부는 확인되지 않았다.
[미확정] 23:24:55부터 요청이 약 3배로 몰린 것은 완료 요청 재시도 폭주이며, 이 동시성 증가가 교착 빈도를 키웠다.
  요청이 3배로 늘어난 것은 지표로 확인되지만, 엔드포인트별 분해가 없어 /complete 집중인지 알 수 없다. 재시도 로그도 없다. 반박 조건을 판단할 수 없다.

### G024
[요약]
러닝 완료 중 크루 통계 갱신(crews.last_run_at UPDATE)이 데드락(1213)으로 실패, 5xx와 에러 로그가 증가
[원인 후보]
같은 크루 행(crews)을 두 트랜잭션이 동시에 UPDATE하며 데드락이 난 것으로 보임. 두 피해자 SQL이 같은 문장이며, 잠금 획득 순서는 로그에 없어 확인 안 됨.
트래픽 증가는 최초 원인으로 보기 어려움. 에러 로그는 23:33:57부터, 요청 증가는 23:34:12부터 올라 에러가 먼저임. 부하가 동시성을 키워 악화시켰을 가능성은 있음.
UnexpectedRollbackException은 내부 통계 갱신 실패로 트랜잭션이 rollback-only 표시된 결과로 보임. 두 메서드의 트랜잭션 경계는 코드로 확인하지 않음.
[가설 검증]
[추정] completeRunning이 크루 통계 등록(enqueue)을 같은 트랜잭션 안에서 REQUIRED로 호출해서, 내부의 crews 갱신 데드락이 바깥 트랜잭션을 rollback-only로 만들었다(UnexpectedRollbackException). 원인은 공유 트랜…
  enqueue는 별도 트랜잭션 없이 completeRunning 트랜잭션에 합류한다. 같은 트레이스의 데드락 후 rollback-only 예외가 로그에 있어 반박 조건(분리 경로, 다른 요청)에 해당하지 않는다.
  근거: src/main/java/com/waytoearth/service/running/RunningServiceImpl.java:229 `// 등록(INSERT)만 하는 거라 경합이 없어 핵심 트랜잭션 안에 있어도 안전함.`
  근거: src/main/java/com/waytoearth/service/crew/CrewStatisticsUpdater.java:50 `crewRepository.updateLastRunAt(membership.getCrew().getId(), LocalDateTime.now(ZoneId.of("Asia/Seoul…`
  근거: 로그 `23:33:46.386 ERROR c.w.exception.GlobalExceptionHandler : 예상치 못한 서버 오류 | org.springframework.transac…`
[미확정] 러닝 완료 경로(completeRunning)와 비동기 크루 통계 처리(CrewStatOutboxProcessor.processOne)가 같은 크루의 crews 행을 서로 다른 순서로 잠가서, 같은 크루 회원들의 완료 요청이 겹칠 때 역순 잠금 데드락이 난다.
  데드락 두 트랜잭션이 모두 crews 갱신(lastRunAt)이고, 이 갱신은 completeRunning의 enqueue 경로에서 나온다. 상대가 processOne이라는 세부는 증거와 맞지 않는다. 핵심(crews 잠금 순서 충돌)은 가능하지만 누가 누구와 충돌했는지 확인되지 않았다.
[미확정] 트래픽 급증(23:34:12부터 초당 요청 약 3배)이 같은 크루 행에 대한 동시 갱신을 늘려 데드락 빈도를 키웠다. 다만 첫 실패가 급증보다 먼저 보이므로 단독 원인은 아닐 가능성이 크다.
  첫 데드락(23:33:42)이 요청 급증 시작(23:34:12)보다 30초 앞서지만, 지표 시각 오차(약 1분) 안이라 선후를 가릴 수 없다. 급증이 빈도를 키웠다는 직접 증거도 없고, 같은 크루 행 경합도 확인되지 않았다.

### G037
[요약]
러닝 완료 중 크루 통계 갱신(crews UPDATE)에서 데드락이 나 23:27:03부터 23건 실패함.
[원인 후보]
동시 러닝 완료 요청 경합: 초당 요청 수가 23:27:33부터 평소 약 1에서 최대 3으로 오르고, 에러 로그도 같은 시기에 늘었음. 다만 요청 증가가 직접 원인인지는 확인 안 됨.
크루 통계 갱신 경로의 잠금 순서 충돌 가능성: 실패한 SQL은 crews UPDATE이지만, 상대 트랜잭션의 SQL과 보유 잠금은 로그에 없어 특정할 수 없음.
조회 시점(알림 직후)에는 잠금 대기가 0건이어서 일시적 충돌일 수 있음. 재현 여부와 상대 트랜잭션은 추가 확인이 필요함.
[가설 검증]
[미확정] 같은 크루의 여러 러닝 완료 요청이 crews 행을 동시에 UPDATE하면서 잠금 획득 순서가 엇갈려 데드락이 났다. 23:27:33부터 트래픽이 3배로 뛰어 동시성이 올랐다.
  데드락 두 트랜잭션이 모두 crews UPDATE에서 충돌한 것은 확인된다. 하지만 같은 크루인지, 잠금 순서가 실제로 엇갈렸는지는 증거에 없다. 반박 조건도 충족되지 않는다: users와 running_record를 먼저 잠근다.
[미확정] crews를 자식으로 참조하는 테이블(outbox, crew_statistics)에 INSERT하면 부모 crews 행에 공유 잠금이 걸리고, 같은 트랜잭션의 crews UPDATE가 그 잠금을 올리려다 두 트랜잭션이 서로 막혀 데드락이 났다.
  데드락은 두 트랜잭션의 crews UPDATE 사이에서 났다. 그러나 outbox/crew_statistics의 crews 외래키 존재와, enqueue 안에서 INSERT가 UPDATE보다 먼저 실행되는지는 증거에 없다.
[미확정] 최근 변경(33d501d, 12-14)이나 러닝 완료 경로 변경이 크루 통계 갱신을 요청 경로 안으로 넣어 잠금 범위를 넓혔고, 재시도나 중복 요청으로 트래픽이 늘었다.
  핵심 원인은 코드로 확인된다. 12-14 커밋 c2b1ec1이 요청 트랜잭션 안에서 crews를 UPDATE하도록 바꿨다. 다만 '재시도나 중복 요청'으로 트래픽이 늘었다는 세부는 증거가 없다.

### G049
[요약]
러닝 완료 중 크루 last_run_at 갱신이 데드락으로 실패해 트랜잭션이 롤백됨
[원인 후보]
같은 크루(crews) 행의 last_run_at을 동시에 UPDATE한 두 트랜잭션이 교착. DB 데드락 기록에 두 트랜잭션 모두 이 UPDATE로 나옴. 상대 잠금 보유자는 로그로 특정 불가.
크루 통계 등록 실패 후 외부 트랜잭션이 rollback-only로 표시되어 UnexpectedRollbackException이 발생함(23:35:08.386). 500 응답의 직접 경로로 보이나 확인은 필요.
23:35 전후 초당 요청이 평소 약 3배로 늘어난 시기와 겹침. 동시 러닝 완료 요청이 같은 크루 행 경합을 키웠을 가능성은 있으나 로그상 인과는 확인되지 않음.
[가설 검증]
[미확정] completeRunning의 크루 통계 반영(crews 갱신)과 비동기 CrewStatOutboxProcessor.processOne이 같은 크루 행을 서로 다른 순서로 잠가 교착이 났다.
  데드락 양쪽이 모두 crews UPDATE이다. 상대가 processOne인지 확인하지 못했다. processOne 코드를 읽지 못했고(잘못된 경로), crews 읽기만 한다는 근거도 코드가 아닌 조회 결과뿐이다.
[미확정] 23:35:34부터 요청이 평소의 약 3배로 몰리면서 같은 크루 행에 완료 요청이 동시에 겹쳐 잠금 경합이 늘었다.
  데드락은 crews 행 UPDATE에서 났지만 로그에는 userId만 있고 crewId가 없어 같은 크루 행 경합인지 확인할 수 없다. 첫 데드락 23:35:04는 요청 증가 시작 23:35:34보다 앞이라 순서도 불명확하다.
[반박] 최근 배포된 TraceIdFilter 추가(33d501d)가 요청 흐름을 바꿔 교착을 유발했다는 가설. 필터 자체는 DB 호출이 없어 가능성이 낮다.
  TraceIdFilter는 트레이스 ID를 응답 헤더와 Sentry 태그에 넣고 chain.doFilter만 호출한다. DB 작업이나 잠금이 없어 교착을 일으킬 경로가 코드에 없다. 가설 자신도 가능성이 낮다고 적었다.

### G065
[요약]
러닝 완료 시 크루 최근 러닝 시각(crews.last_run_at) UPDATE에서 DB 데드락이 23회 발생해 요청이 실패함
[원인 후보]
같은 crews 행을 갱신하는 트랜잭션끼리 잠금 대기가 맞물려 데드락이 난 것으로 보임. 데드락 양쪽 SQL이 모두 같은 UPDATE 문임
동시 요청 증가와 시점이 겹침. 초당 요청이 평소 0.98에서 최대 3.06으로 23:31:45부터 올랐다. 인과관계는 로그만으로 확정 못 함
완료 경로가 running_record, users, crews, crew_statistics 등 여러 테이블에 쓰므로 트랜잭션별 잠금 순서가 다를 수 있음. 아직 확인되지 않음
[가설 검증]
[미확정] completeRunning 동기 경로에서 같은 크루의 crews 행을 여러 요청이 동시에 UPDATE하면서 잠금 순서가 엇갈려 데드락이 났다. 요청 증가(0.98→3.05/s)가 동시성을 키웠다.
  데드락의 두 트랜잭션이 모두 crews 갱신이고, 이 갱신은 completeRunning 안에서 일어난다. 하지만 같은 크루인지, 두 트랜잭션의 잠금 순서가 실제로 엇갈렸는지는 증거에 없다. 반박 조건은 해당하지 않는다.
[미확정] 비동기 아웃박스 처리(CrewStatOutboxProcessor.processOne)가 crew_statistics/crews를 동기 경로와 반대 순서로 잠가 두 경로가 서로 데드락을 만들었다.
  데드락의 두 트랜잭션이 모두 crews UPDATE(updateLastRunAt)이고 아웃박스 쿼리가 없다. processOne의 첫 잠금은 outbox 행이며 crews는 읽기로만 보인다. 반박도 확인도 안 된다.
[반박] 최근 배포된 TraceIdFilter(33d501d, 12-14)가 원인일 것이라는 가설. 단, 이 필터는 헤더와 Sentry 태그만 설정하므로 DB 잠금과 인과가 약하다.
  TraceIdFilter는 트레이스 ID를 헤더와 Sentry 태그에만 쓰고 DB나 트랜잭션을 건드리지 않는다. 데드락은 crews 갱신의 잠금 문제이므로 인과가 없다고 본다.

### G075
[요약]
러닝 완료 시 크루 통계 반영 중 DB 데드락(1213)이 23건 발생했고 요청이 실패함
[원인 후보]
crews.last_run_at 갱신(크루 통계 반영) 두 트랜잭션이 데드락에 걸림. 첫 실패 23:25:46, 23건 기록됨
23:26:16부터 초당 요청이 최대 3.05건으로 늘고 에러 로그도 23:26:01부터 증가해 부하 시점과 겹침. 인과는 미확인
UnexpectedRollbackException은 데드락 후 rollback-only 상태에서 나온 후속 오류로 보임. 5xx 비율 평소값 부족으로 영향 규모는 판단 불가
[가설 검증]
[미확정] completeRunning 트랜잭션이 crews 행을 UPDATE하면서 crew_statistics 등 다른 테이블 잠금 순서가 경로마다 달라 교차 데드락이 난다.
  completeRunning이 crews를 UPDATE하는 경로는 코드로 확인된다. 하지만 데드락의 두 대기 SQL이 모두 crews UPDATE이고 crew_statistics는 없다. 교차 잠금 순서가 경로마다 다르다는 근거도 아직 없다.
[미확정] 23:26부터 요청이 약 3배로 몰리며 실패 요청의 재시도가 같은 crews 행 경합을 증폭시켜 데드락 빈도가 올라갔다.
  데드락은 23:25:46에 처음 나왔고 요청 급증은 23:26:16부터인데, 이 차이는 지표의 1분 시각 오차 안이라 선후를 가릴 수 없다. 재시도 로그도 없어 '재시도 증폭'은 확인되지 않는다.
[반박] 비동기 CrewStatOutboxProcessor.processOne이 outbox 행을 지우면서 crews를 갱신해, 요청 경로의 crews UPDATE와 서로 반대 순서로 잠근다.
  [DB 상태]의 데드락 두 트랜잭션은 모두 crews를 갱신하는 CrewEntity.lastRunAt UPDATE이고 outbox 삭제가 아니다. 가설의 반박 조건에 해당한다.

### G077
[요약]
러닝 완료 중 크루 lastRunAt 갱신 UPDATE가 DB 데드락(1213)으로 실패해 트랜잭션이 롤백됨
[원인 후보]
같은 crews 행을 동시에 갱신한 두 트랜잭션 간 데드락. 최근 데드락 기록에도 같은 UPDATE 두 건이 있음. 상대 트랜잭션과 잠금 순서는 로그에 없어 미확인.
23:28:34부터 같은 데드락이 23건 반복. 에러 로그는 23:28:49부터, 요청량은 23:29:04부터 증가해 요청 급증이 원인이라고 단정하기 어려움.
데드락 후 Spring이 트랜잭션을 rollback-only로 표시해 UnexpectedRollbackException(500)이 발생. 이는 데드락의 결과로 보이며 별도 원인은 로그에서 확인되지 않음.
[가설 검증]
[미확정] 23:29:04부터 요청량이 평소의 약 3배로 늘면서 같은 크루 여러 멤버의 완료 요청이 동시에 같은 crews 행을 갱신해 경합이 커졌다.
  요청량 증가와 데드락은 함께 보이지만, 교착한 두 트랜잭션이 같은 크루 id를 갱신했는지 증거에 없다. 에러가 23:28:34부터 시작해 요청 증가(23:29:04)보다 앞서는데, 이 차이는 1분 안쪽이라 순서 판단 근거가 되지 않는다.
[반박] completeRunning 트랜잭션의 crews.last_run_at 갱신과 비동기 outbox 처리가 같은 크루 행을 서로 다른 순서로 잠가 교착이 생겼다.
  교착의 두 트랜잭션이 모두 같은 crews.last_run_at 갱신 문장이다. 이 갱신을 쓰는 코드는 completeRunning 경로뿐이고, processOne 경로는 crews를 읽기만 한다고 확인됐다.
[반박] 최근 배포된 TraceIdFilter(33d501d) 또는 JWT 필터 변경이 DB 잠금 교착을 만들었을 가능성. 두 변경 모두 DB 쓰기 경로가 아니다.
  TraceIdFilter는 트레이스 ID를 헤더와 Sentry 태그에만 기록하고 DB를 건드리지 않는다. 데드락은 completeRunning 경로의 crews UPDATE에서 났다. JWT 쪽 변경도 import 정리와 주석 수준이다.

### G106
[요약]
러닝 완료 시 크루 통계 반영(crews.last_run_at UPDATE)에서 DB 데드락 발생, 앞뒤 10분간 23건 실패
[원인 후보]
같은 크루 행(crews)을 갱신하는 동시 러닝 완료 트랜잭션들이 잠금을 서로 다른 순서로 잡았을 가능성. 상대 트랜잭션의 전체 SQL이 로그에 없어 단정 불가.
23:36:55부터 초당 요청이 평소 약 1에서 최대 3으로 늘어 동시 충돌이 잦아졌을 수 있음. 요청 증가가 원인인지 결과인지는 시각 오차 때문에 판단 불가.
[가설 검증]
[미확정] 완료 요청 트랜잭션과 크루 통계 처리 트랜잭션이 crews 행을 서로 다른 순서로 잠가서 교차 데드락이 났고, 2번째 트랜잭션이 롤백되었다.
  교차 데드락이라는 핵심 메커니즘은 막지 못한다. 그러나 두 번째 트랜잭션이 통계 처리가 아니라 completeRunning의 enqueue 경로(crews UPDATE)였고, 통계 처리 쪽은 crews를 읽기만 해서 세부가 어긋난다.
[미확정] 23:36:55 이후 요청 3배 증가는 실패한 클라이언트의 재시도가 몰린 결과이며, 데드락 빈도를 키웠을 가능성이 있다(확인 불가: 요청의 사용자 분포는 지표에 없음).
  요청 3배 증가가 재시도 때문이라는 근거가 없다. 같은 userId가 16초 간격으로 두 번 보이지만(5, 3) 재시도로 보기엔 부족하고, 증가분의 사용자·경로 분포는 증거에 없다. 반박 조건도 충족되지 않는다.
[반박] 완료 트랜잭션이 running_record와 crew_stat_update_outbox, crew_statistics를 잠근 뒤 crews를 잠그고, 아웃박스 처리 쪽은 반대 순서로 잠가 잠금 순서가 엇갈렸다.
  DB 데드락의 두 트랜잭션이 모두 crews 갱신 SQL이다. 아웃박스 처리(processOne)는 crews를 읽기만 하므로 가설의 반대편 잠금 주체가 아니다.

### G109
[요약]
러닝 완료 중 크루 통계 갱신(crews.last_run_at UPDATE)이 DB 데드락(1213)으로 실패해 500 오류가 발생함
[원인 후보]
crews 행의 last_run_at UPDATE 간 DB 잠금 충돌로 데드락 발생 가능. 로그에 상대 트랜잭션과 잠금 순서가 없어 상세 원인은 미확인
23:33:01부터 초당 요청이 평소 약 1.0에서 최대 3.05로 늘고 에러도 함께 증가함. 부하가 충돌 빈도를 높였는지는 로그만으로 미확인
데드락 피해 트랜잭션이 rollback-only로 표시되어 UnexpectedRollbackException이 전파되고 500으로 이어진 것으로 보임
[가설 검증]
[미확정] 같은 크루에 대한 두 러닝 완료 트랜잭션이 자식 테이블 insert로 crews 행에 공유 잠금을 먼저 잡고, 이후 crews UPDATE에서 배타 잠금으로 승격하려다 서로 막혀 데드락이 났다.
  데드락 두 트랜잭션이 모두 crews UPDATE에서 막혔고 completeRunning 안에서 crews 갱신이 일어나는 것은 확인된다. 그러나 자식 테이블 insert가 먼저 S잠금을 잡았는지, 두 트랜잭션이 같은 crews 행인지는 증거에 없다.
[반박] 비동기 이벤트 경로 CrewStatOutboxProcessor.processOne이 별도 트랜잭션으로 같은 크루 행(crews)을 갱신하며 러닝 완료 트랜잭션과 서로 다른 순서로 잠가 교차 데드락을 만들었다.
  processOne은 crews를 읽기만 하고 갱신하지 않는다. 데드락의 두 트랜잭션은 모두 crews를 UPDATE했고, 실패 요청은 completeRunning 쪽에서 났다. processOne이 crews 잠금의 한쪽일 근거가 없다.
