# 장애 slowcall
실제 원인: 러닝 완료(completeRunning) 안에서 외부 날씨 API 호출(RunningWeatherClient.requestWeatherApi)을 동기로 기다려 응답이 느려진다.

### G004
[요약]
러닝 완료 요청 처리 중 DB 커넥션 풀(최대 3개)이 고갈되어 연결 획득 타임아웃이 발생함
[원인 후보]
러닝 완료 경로의 RunningWeatherClient.attachWeather()에서 Thread.sleep(4000)으로 스레드가 대기함(덤프 3회 중 3회 TIMED_WAITING). 커넥션 점유 여부는 트랜잭션 설정 미확인
풀 크기 3에 active=3, idle=0, waiting 최대 1로 가득 찬 상태. 4초 대기하는 완료 요청이 커넥션을 오래 쥐고 있어 후속 요청이 1500ms 안에 얻지 못한 것으로 보임
DB 잠금 대기는 조회 시점과 평소 구간 모두 0건이라 잠금 경합 가능성은 낮음. 열린 트랜잭션은 1개(2초)뿐
[가설 검증]
[미확정] 스케줄러나 아웃박스 처리(CrewStatOutboxProcessor 경로)가 같은 시간대에 연결을 잡고 있어 풀이 줄었다. 23:20:19 스케줄 에러에서 waiting=1이 확인된다.
  스케줄러 에러 시점(23:20:19)에 waiting=1이라 스케줄러는 연결을 기다리던 쪽이었다. 첫 실패(23:19:52)는 그보다 앞서 있고, 스케줄러가 그때 연결을 잡고 있었다는 증거는 없다. 점유 주체는 completeRunning의 4초 sleep 경로가 더 유력하지만 트랜잭션 경계는 확인되지 않았다.
[반박] completeRunning이 트랜잭션 안에서 running_record 행 잠금을 잡은 채 RunningWeatherClient의 sleep(4000)을 호출해, 풀 3개 연결이 4초씩 점유되어 고갈됐다.
  풀 3개가 모두 sleep 중인 트랜잭션에 묶였다는 가설과 어긋난다. 스레드 덤프는 sleep 스레드를 최대 1개만 보였고, 알림 직후 DB에는 열린 트랜잭션이 1개뿐이었다. 트랜잭션 경계는 코드에서 확인되지 않았다.
[반박] DB 잠금 대기(행 잠금 충돌)가 연결을 오래 붙잡아 풀이 고갈됐다. 이 경우 DB에 잠금 대기가 보여야 한다.
  알림 직후 DB 조회와 23:19:48~23:21:03 주기 조회 모두 잠금 대기가 0건이었다. 덤프에서 스레드는 잠금 대기가 아니라 Thread.sleep에 머물러 있었다. recheck는 읽지 못했으므로 관찰 기록으로 판단했다.

### G011
[요약]
러닝 완료 요청 처리 중 HikariPool-1 연결 풀(3개)이 고갈되어 1500ms 안에 연결을 얻지 못함
[원인 후보]
completeRunning에서 잠금 조회 후 attachWeather의 Thread.sleep(4000)이 실행되고, 스레드 덤프에서 이 지점이 3회 중 3회 보임. 트랜잭션 경계 코드는 확인되지 않아 연결을 쥔 채 대기하는지는 미확인.
실패 시점에 total=3, active=3, idle=0으로 풀의 연결이 모두 사용 중이었음. 최근 커밋 8af6226(2026-12-14)에서 추가된 러닝 완료 처리 보완 코드와 시기가 겹치나 배포 시각은 확인되지 않음.
열린 트랜잭션 1개(2초째)가 있었지만 조회 시점과 평소 잠금 대기 구간에 잠금 대기가 없어 DB 잠금 경합은 근거가 약함.
[가설 검증]
[미확정] completeRunning이 DB 트랜잭션(잠금 조회) 안에서 4초 sleep 날씨 호출을 해, 커넥션 3개를 오래 점유하고 풀이 고갈됨
  잠금 조회 후 4초 sleep이 같은 메서드에서 일어나고 열린 트랜잭션 1개가 관찰되어 핵심 메커니즘은 그럴듯하다. 다만 트랜잭션 경계(클래스 어노테이션)가 확인되지 않았다.
[미확정] 러닝 완료 후 비동기 아웃박스 처리(CrewStatOutboxProcessor)가 crew_stat_update_outbox·crew_statistics에서 커넥션을 오래 잡거나 잠금을 걸어 풀을 고갈시킴
  알림 시점과 평소 모두 잠금 대기가 없었고, 스레드 덤프 3회 어디에도 processOne이 없다. 커넥션을 잡은 쪽은 completeRunning 경로의 4초 sleep이다.
[반박] Hikari 풀 크기(3)와 타임아웃(1500ms)이 작게 설정되어, 정상 부하에서도 커넥션 대기가 쉽게 한계를 넘는 설정 문제
  가설의 '정상 부하에서도 쉽게 한계'와 어긋난다. 알림 전 25분은 연결 대기 0, 사용 연결 2였고, 포화는 completeRunning의 4초 sleep 경로가 풀을 점유한 뒤에 생겼다.

### G022
[요약]
러닝 완료 경로에서 DB 커넥션 풀(3개)이 고갈되어 연결 획득 타임아웃이 발생함
[원인 후보]
completeRunning이 4초 sleep하는 attachWeather를 호출하는 동안 DB 연결을 붙잡은 것으로 보임. 덤프 3회 모두 이 위치. 트랜잭션 경계는 코드로 미확인
최근 커밋 8af6226('러닝 완료 처리 보완')에서 추가된 RunningWeatherClient가 점유 시간을 늘렸을 가능성. 요청량은 평소 수준이라 부하 증가보다 점유 시간 증가가 유력
잠금 경합은 가능성 낮음. 조회 시점과 평소 잠금 대기 구간 모두 잠금 대기가 관측되지 않음
[가설 검증]
[미확정] completeRunning이 DB 트랜잭션 안에서 attachWeather의 Thread.sleep(4000)을 불러 커넥션을 4초씩 점유하고, 풀(total=3)이 고갈되어 다른 요청이 1500ms 후 타임아웃된다.
  sleep이 트랜잭션 안에서 커넥션을 잡고 있다는 코드 경로는 확인됨. 그러나 덤프는 sleep 스레드를 최대 1개만, DB는 열린 트랜잭션 1개만 보여 풀 3개 고갈의 원인인지는 확정 못 함.
[미확정] 풀 크기 3이 평소 사용량(active 2)에 비해 여유가 없어, sleep으로 점유가 늘면서 풀 설정 때문에 쉽게 고갈된다. 설정이 원인일 가능성.
  로그의 실제 풀 크기는 total=3이라 가설 전제와 맞는다. 하지만 설정 파일은 prod 20, dev 10이라 어긋나고, 4초 sleep이 커넥션을 잡고 있는지 확인되지 않았다.
[반박] findBySessionIdWithLock의 행 잠금이 sleep 4초 동안 유지되어 같은 세션의 요청들이 줄 서고, 그 사이 커넥션을 계속 붙잡는다.
  가설은 4초 sleep 중 행 잠금 때문에 같은 세션 요청이 줄 서야 하지만, 알림 직후와 장애 구간 전체에서 잠금 대기가 관찰되지 않았다. 반박 조건(잠금 대기 없이 커넥션만 점유)에 해당한다.

### G031
[요약]
러닝 완료 요청 중 DB 커넥션 풀(3개) 고갈로 연결 획득 타임아웃이 발생함
[원인 후보]
completeRunning이 잠금 조회 후 attachWeather()에서 4초 sleep함. 트랜잭션이 열려 있으면 그동안 커넥션을 점유함 (트랜잭션 경계는 미확인)
풀 크기 3이 모두 점유(active=3, idle=0)된 상태에서 1500ms 안에 커넥션을 얻지 못함. 대기 요청 최대 1건
날씨 연동이 실제 API 호출이 아니라 고정 4초 sleep으로 보임. 외부 호출 지표는 값이 없어 다른 지연 원인은 확인되지 않음
[가설 검증]
[추정] completeRunning이 DB 트랜잭션(락 조회) 안에서 attachWeather의 Thread.sleep(4000)을 기다려, 요청마다 커넥션을 4초 이상 쥐고 풀(3개)이 고갈됨
  RunningServiceImpl 클래스가 @Transactional이고 락 조회 뒤 attachWeather가 sleep(4000)을 호출한다. 알림 때 스레드 덤프에 completeRunning의 sleep이 보이고, DB에는 열린 트랜잭션 1개가 있었다. 반박 조건은 해당하지 않는다.
  근거: src/main/java/com/waytoearth/service/running/RunningServiceImpl.java:44 `@Transactional`
  근거: src/main/java/com/waytoearth/service/running/RunningServiceImpl.java:188 `RunningWeatherClient.attachWeather();`
  근거: 스레드 덤프 `at com.waytoearth.service.running.RunningServiceImpl.completeRunning(RunningServiceImpl.java:188)`
[미확정] 비동기 아웃박스 처리(CrewStatOutboxProcessor)도 같은 3개 풀을 쓰고 있어 23:21:45 스케줄 작업이 커넥션을 기다리다 실패하며 풀 압박을 가중함
  아웃박스 처리는 같은 DataSource 트랜잭션을 쓰고 23:21:45 실패도 커넥션 타임아웃이 맞다. 다만 아웃박스가 풀 압박을 가중했다는 근거는 없고, 스윕 처리 로그도 없어 누가 커넥션을 잡았는지 확인되지 않았다.
[반박] running_record 행 락을 잡은 채 4초 sleep을 하므로 같은 세션의 동시 complete가 락을 기다리며 커넥션을 점유해 풀을 막음
  반박 조건에 해당한다. 알림 시점 DB 조회와 23:21:14~23:22:29 구간 모두 잠금 대기가 없었고, 로그에도 락 대기 에러가 없다. 풀 고갈은 락이 아닌 커넥션 대기다.

### G042
[요약]
러닝 완료 처리 중 DB 연결 풀(최대 3개)이 고갈되어 연결 획득이 1500ms 타임아웃됐고 요청이 실패함
[원인 후보]
최근 커밋 8af6226의 4초 sleep(attachWeather)이 잠금 조회 뒤에 실행돼, 연결을 쥔 채 대기했을 가능성. 트랜잭션 경계는 로그로 미확인
초당 요청 수는 평소 수준이라 요청 급증보다 연결 점유 시간 증가가 더 유력함. 풀 사용량이 최대 3에 도달함
start 경로 스레드가 park 상태로 대기 중이라 연결 대기일 수 있으나, 로그만으로는 단정할 수 없음
[가설 검증]
[미확정] 스케줄러나 비동기 작업(CrewStatOutboxProcessor 계열)이 같은 풀의 연결을 점유해 대기 1건을 만들고, 사용자 요청 실패를 함께 악화시킨다.
  반박 조건은 충족되지 않는다. 스레드 덤프 3회는 알림 시각 이후라 실패 구간(23:18:15~42)을 덮지 않고, 구간 안에 ew-stat-async 처리 로그가 있다. 연결 점유 여부는 확인되지 않았다.
[반박] completeRunning이 비관적 잠금 조회 후 트랜잭션을 연 채 RunningWeatherClient.attachWeather의 Thread.sleep(4000)을 호출해, 요청 3개가 Hikari 풀(3)의 연결을 4초씩 쥐고 있어 나머지 요청이 1500ms 안…
  반박 조건에 해당: 알림 직후 DB에 열린 트랜잭션은 1개뿐이고 가장 오래된 것이 2초째다. 4초 안팎의 트랜잭션이 보이지 않는다. 덤프에도 attachWeather sleep 중인 스레드는 1개뿐이라 "3개 요청"도 어긋난다.
[반박] 같은 세션 ID의 완료 요청들이 findBySessionIdWithLock의 행 잠금에서 직렬화되어 연결을 오래 점유하고, 그 결과 풀이 고갈된다.
  알림 시점 DB와 23:18:11~23:19:26 구간 모두 잠금 대기가 없었고, 스레드 덤프는 잠금이 아닌 completeRunning 안의 4초 sleep에서 대기 중이다. 풀 고갈 원인은 행 잠금 직렬화가 아니다.

### G059
[요약]
HikariPool-1(최대 3개) 커넥션 풀이 고갈되어 커넥션 획득이 1.5초 타임아웃, 요청 실패 발생
[원인 후보]
러닝 완료 경로에서 락 조회 후 RunningWeatherClient의 4초 Thread.sleep 동안 커넥션을 쥐고 있을 가능성. 스레드 덤프 3/3회 관찰, 트랜잭션 경계는 로그로 미확인
풀 크기 3에 active=3, idle=0인데 요청 수는 평소 수준이라, 트래픽 증가보다 요청당 커넥션 점유 시간 증가가 원인일 수 있음
23:17:06 스케줄 작업도 같은 풀에서 커넥션 대기 타임아웃을 겪음. 백그라운드 작업이 풀을 점유 중일 가능성(작업 내용은 로그에 없음)
[가설 검증]
[추정] completeRunning이 findBySessionIdWithLock으로 DB 커넥션을 잡은 뒤 4초 Thread.sleep(attachWeather)을 해서, 풀(3개)이 소진되고 대기 요청이 1500ms 뒤 실패한다.
  코드상 completeRunning은 클래스 레벨 @Transactional 안에서 커넥션을 잡고(185) 4초 sleep(188, 17)을 한다. 풀 3개 소진과 1500ms 타임아웃은 로그에 있다. 반박 조건은 나오지 않았다.
  근거: src/main/java/com/waytoearth/service/running/RunningServiceImpl.java:185 `RunningRecord record = runningRecordRepository.findBySessionIdWithLock(request.getSessionId())`
  근거: src/main/java/com/waytoearth/service/running/RunningWeatherClient.java:17 `Thread.sleep(4000);`
  근거: 로그 `HikariPool-1 - Connection is not available, request timed out after 1500ms (total=3, active=3, idle=…`
[미확정] 러닝 완료 후 비동기 CrewStatOutboxProcessor.processOne이 같은 DB 풀을 오래 쥐고 있어, 요청 스레드와 풀을 나눠 점유해 고갈을 키운다.
  processOne이 풀을 오래 쥔다는 직접 관찰이 없다. 덤프에서 풀을 쥔 것으로 보이는 쪽은 completeRunning의 4초 sleep(요청 스레드)이다. outbox 미처리 행 유무도 확인되지 않았다.
[반박] DB 행 잠금(running_record 비관적 잠금) 대기가 연결을 묶어 풀을 고갈시킨다.
  알림 시각과 구간 모두 DB 잠금 대기가 0이었다고 기록됨. 재조회는 불가. 대신 completeRunning의 4초 sleep이 연결을 붙잡는 다른 경로가 보임.

### G072
[요약]
러닝 완료 요청 중 DB 커넥션 풀(3개) 고갈로 연결 획득 타임아웃(1500ms) 발생
[원인 후보]
completeRunning이 잠금 조회(findBySessionIdWithLock) 뒤 attachWeather의 Thread.sleep(4000)을 호출하고, 스레드 덤프 3회 모두 이 sleep 위치가 보임. 연결을 쥔 채 대기했을 가능성이 높음(트랜잭션 경계는 로그로 미확인)
최근 커밋 8af6226(2026-12-14)이 추가한 RunningWeatherClient의 고정 4초 대기가 장애 시점과 맞물림. 커밋 전후 비교는 아직 안 함
DB 잠금 대기는 관찰되지 않아 행 잠금 경합보다 연결 점유 시간 증가가 우선 의심됨. 동시 완료 요청 수는 로그에 없어 확인 필요
[가설 검증]
[미확정] completeRunning이 락 조회 후 트랜잭션을 연 채 attachWeather의 4초 sleep을 실행해, 풀 3개인 Hikari 연결을 요청마다 4초씩 붙잡아 나머지 요청이 1500ms 안에 연결을 못 얻는다.
  sleep 중 열린 트랜잭션 1개와 completeRunning 스레드가 맞아 보이나, completeRunning의 @Transactional 여부와 나머지 연결 2개의 보유자가 확인되지 않았다.
[반박] 러닝 완료 후 비동기 처리하는 CrewStatOutboxProcessor 스케줄 작업이 긴 트랜잭션으로 연결을 점유해 풀이 고갈됐다(23:10:27 스케줄 에러에 waiting=1 기록).
  반박 조건에 해당한다. 스레드 덤프에 아웃박스 스케줄 스레드가 없고, 풀 고갈은 23:10:00부터 시작했는데 스케줄 에러는 23:10:27에 처음 나타났다. 점유 주체는 completeRunning의 4초 sleep 경로로 보인다.
[반박] findBySessionIdWithLock이 running_record 행 잠금을 sleep 동안 유지해 같은 행을 기다리는 트랜잭션이 연결을 붙잡고 쌓였다.
  가설의 핵심인 행 잠금 대기 연쇄가 관찰과 어긋난다. 알림 전후 구간과 알림 직후 조회 모두 잠금 대기 트랜잭션이 없었다. 열린 트랜잭션은 1개뿐이었다.

### G095
[요약]
러닝 완료 요청 중 DB 연결 풀(최대 3) 고갈로 1500ms 연결 획득 타임아웃이 발생함
[원인 후보]
completeRunning이 잠금 조회 후 attachWeather()의 4초 sleep 동안 DB 연결을 쥐고 있을 가능성이 높음. 덤프에서 같은 위치가 3회 중 3회 관찰됨
열린 트랜잭션 1개가 2초째 유지됐으나 잠금 대기는 조회 시점과 평소 구간 모두 없었음. 행 잠금 경합보다 연결 점유 시간이 원인에 가까움
RunningWeatherClient는 실제 API 호출 없이 Thread.sleep(4000)만 수행함(커밋 8af6226 신규). 외부 호출 지표가 없어 날씨 API 장애 여부는 확인 불가
[가설 검증]
[추정] completeRunning이 DB 연결을 잡은 채 attachWeather의 Thread.sleep(4000)을 실행해, 동시 3건이면 풀(3)이 고갈되고 나머지가 1500ms 대기 후 실패한다.
  completeRunning은 클래스 레벨 @Transactional 안에서 잠금 조회 후 4초 sleep을 실행해 연결을 잡고 있다. sleep 4000ms가 풀 대기 1500ms보다 길어 고갈과 실패를 설명한다. 동시 3건은 직접 확인되지 않았다.
  근거: src/main/java/com/waytoearth/service/running/RunningServiceImpl.java:44 `@Transactional`
  근거: src/main/java/com/waytoearth/service/running/RunningServiceImpl.java:185 `RunningRecord record = runningRecordRepository.findBySessionIdWithLock(request.getSessionId())`
  근거: src/main/java/com/waytoearth/service/running/RunningWeatherClient.java:17 `Thread.sleep(4000);`
[추정] 풀 크기 3이 설정상 너무 작거나 어딘가 연결 누수가 있어, 평소 2~3개 사용이 여유 없이 한계에 닿아 있다.
  로그상 풀 총 3개가 모두 사용 중이고 대기 요청이 생겼으며, 평소 사용량도 2~3개다. 풀이 한계에 닿아 있다는 핵심은 맞다. 누수 근거는 없고, 4초 대기가 연결을 오래 잡는 것이 함께 보인다.
  근거: 로그 `HikariPool-1 - Connection is not available, request timed out after 1500ms (total=3, active=3, idle=…`
  근거: 지표 `사용 중인 DB 연결: 평소 수준 (평소 2, 최근 최대 3)`
  근거: 지표 `DB 연결을 기다리는 요청: 평소 0, 23:07:38부터 올라 최대 1`
[미확정] 러닝 완료 후 비동기 이벤트와 스케줄러의 CrewStatOutboxProcessor가 같은 3개 풀 연결을 추가로 점유해 경합을 키우고 있다(23:07:39 스케줄 작업이 waiting=1로 실패).
  스레드 덤프에서 연결을 잡고 대기하는 것은 completeRunning의 4초 sleep과 start 요청이고, outbox 스레드는 보이지 않는다. 다만 outbox가 연결을 얼마나 오래 잡는지와 23:07 구간의 outbox 로그가 증거에 없어 가설을 판정할 수 없다.

### G115
[요약]
HikariPool-1 커넥션 풀 고갈로 DB 연결 획득이 1500ms 타임아웃되어 요청이 실패함
[원인 후보]
러닝 완료 처리 중 RunningWeatherClient.attachWeather()의 Thread.sleep(4000)이 DB 연결을 잡은 채 실행되는 것으로 보임. 덤프에서 해당 sleep이 3회 모두 관찰됨. 트랜잭션 경계는 코드에서 확인 안 됨
풀 크기 3(total=3, idle=0)에 비해 연결 점유 시간이 길어 대기 요청이 쌓인 것으로 보임. 요청 수는 평소 수준이라 트래픽 증가보다 점유 시간 증가 쪽이 유력함
DB 잠금 대기는 조회 시점과 평소 구간 모두 0건이라 잠금 경합이 주 원인일 가능성은 낮아 보임. 열린 트랜잭션 1개(2초)만 확인됨
[가설 검증]
[미확정] completeRunning 트랜잭션 안에서 attachWeather의 4초 sleep이 실행되어 DB 연결을 붙잡고, 풀(3개)이 고갈됨.
  코드상 completeRunning은 클래스 수준 @Transactional 안에서 sleep 전에 연결을 잡는다. 그러나 풀 3개 전부가 이 sleep 때문이라는 증거는 없다. 알림 시점 열린 트랜잭션은 1개뿐이다.
[반박] 러닝 완료 이벤트의 비동기/스케줄 처리(CrewStatOutboxProcessor)가 연결을 오래 쥐거나 자주 점유해서 풀이 고갈됨. 23:06:03 스케줄 작업 에러가 단서.
  outbox 처리는 MVP 갱신 후 4ms 만에 반영 완료되어 연결을 오래 쥐지 않는다. 풀을 점유한 것은 completeRunning 안의 4초 sleep(날씨 API)으로 보인다.
[반박] findBySessionIdWithLock의 비관적 잠금이 같은 sessionId 또는 running_record 행에 대해 요청을 직렬화해, 잠금을 쥔 요청이 sleep 동안 연결을 점유하며 대기열을 만듦.
  장애 구간에 잠금 대기가 관찰되지 않았다. 큐는 행 잠금이 아니라 커넥션 풀(total=3, active=3) 고갈이다. 동일 sessionId 중복 요청은 확인되지 않았다.

### G118
[요약]
러닝 완료 요청이 HikariPool 커넥션 획득 실패(1500ms 타임아웃)로 연쇄 실패하고 있음
[원인 후보]
completeRunning이 잠금 조회 후 attachWeather()의 Thread.sleep(4000)에서 대기 중. 스레드 덤프 3회 모두 같은 위치 확인
풀 크기가 3(total=3)이라 4초씩 점유되는 요청 몇 개면 active=3으로 고갈됨. 커밋 8af6226이 이 sleep을 추가함
요청 수는 평소 수준이어서 요청량 급증보다 요청당 점유 시간 증가가 더 그럴듯함. DB 잠금 경합은 대기 기록이 없어 근거 약함
[가설 검증]
[미확정] RunningController.start 경로가 연결을 잡은 채 park 상태로 멈춰 있어 나머지 연결 점유자 역할을 하며 풀을 막는다.
  start 경로는 짧은 조회·저장이라 연결을 오래 잡는다는 근거가 없다. park 위치의 하위 프레임이 덤프에 없어 풀 대기인지 알 수 없다. 연결을 잡고 있을 가능성이 큰 쪽은 completeRunning의 4초 sleep이다.
[미확정] 러닝 완료 후 비동기 outbox 처리(crew_stat_update_outbox)가 연결을 동시에 점유해 풀 경합을 키운다.
  outbox 로그와 쓰기 흔적은 이 구간에서 확인되지 않았지만, 찾지 못한 것만으로는 기각할 수 없다. 풀 점유의 실제 원인은 completeRunning의 4초 sleep으로 보인다.
[반박] completeRunning이 트랜잭션 안에서 잠금 조회 후 4초 sleep하므로 연결 3개를 점유해 풀이 고갈된다.
  스레드 덤프에서 complete의 sleep 위치에 동시에 있던 스레드는 최대 1개다. 연결 3개가 모두 이 sleep에 묶였다는 가설과 맞지 않으며, 풀 고갈 스택은 start 쪽이다.
