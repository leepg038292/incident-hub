# 장애 slowcall
실제 원인: 러닝 완료(completeRunning) 안에서 외부 날씨 API 호출(RunningWeatherClient.requestWeatherApi)을 동기로 기다려 응답이 느려진다.

### G007
[요약]
러닝 완료 요청 처리 중 DB 커넥션 풀(최대 3개) 고갈로 1500ms 연결 대기 타임아웃이 발생함
[원인 후보]
completeRunning의 attachWeather()가 Thread.sleep(4000)으로 대기하며, 스레드 덤프 3회 모두 이 위치였음. DB 연결을 쥔 채 대기하면 1500ms 타임아웃을 넘김 (트랜잭션 범위는 코드로 미확인)
풀 최대 3개가 모두 사용 중(idle 0)이고 대기 요청이 최대 1건임. 4초 대기 중인 완료 요청들이 연결을 점유해 고갈된 것으로 보이나, 연결 반환 시점은 로그에 없음
행 잠금(findBySessionIdWithLock) 경합 가능성은 있으나 근거가 약함. 조회 시점과 15:50:06~15:51:21 구간 모두 잠금 대기가 0건이었음
[가설 검증]
[미확정] completeRunning이 DB 연결을 쥔 채 4초 sleep하는 날씨 호출을 해서, 풀 3개가 그 요청들에 묶여 고갈된다.
  핵심 메커니즘은 코드로 확인됨: 클래스 전체 @Transactional 아래에서 DB 조회 후 4초 sleep. 하지만 풀 3개 점유 요청 수를 설명하지 못함: 덤프는 sleep 중 최대 1개, DB 열린 트랜잭션은 1개뿐.
[미확정] 날씨 sleep과 무관한 다른 장기 트랜잭션(아웃박스 처리 등)이 연결을 잡고 있어 풀이 고갈된다.
  날씨 sleep 요청 밖의 장기 트랜잭션은 증거에 없고 반박도 안 됨. 점유 연결 3개 중 completeRunning으로 설명되는 것이 몇 개인지 확인되지 않음. 트랜잭션 경계 확인 필요.
[미확정] Hikari 최대 풀 크기가 3으로 작게 설정되어 소수의 느린 요청만으로도 연결 고갈이 쉽게 일어난다.
  인용한 근거를 확인하지 못함

### G016
[요약]
러닝 완료 요청 처리 중 DB 커넥션 풀(최대 3개)이 고갈되어 요청이 1500ms 후 타임아웃됨
[원인 후보]
completeRunning이 잠금 조회 후 attachWeather()의 Thread.sleep(4000)을 호출하고, 스레드 덤프 3회 중 3회 같은 위치에서 대기함. 커넥션을 쥔 채 대기했을 가능성이 높음(트랜잭션 경계는 코드상 미확인)
HikariPool 최대 크기가 3(total=3)이라 4초씩 점유하는 요청 몇 개만으로도 idle=0, waiting이 생기는 구조로 보임. 풀 설정값 자체는 로그로 확인하지 않음
잠금 경합은 근거가 약함. 조회 시점과 평소 주기 구간 모두 잠금 대기가 없었음. 15:48:45~15:50:00 사이 잠금 대기도 관찰되지 않음
[가설 검증]
[추정] JWT 필터 쪽 변경이 원인이라는 증거는 없다. 필터 스레드는 RUNNABLE이며 DB 대기 줄이 없어 커넥션 고갈의 원인으로 보기 어렵다.
  JWT 필터는 토큰 검증과 Redis 블랙리스트 조회만 하고 DB 테이블을 쓰지 않는다. 커넥션을 잡고 4초 sleep하는 곳은 completeRunning 쪽이다. 반박 조건에 해당하지 않는다.
  근거: src/main/java/com/waytoearth/config/jwt/JwtAuthenticationFilter.java:41 `if (tokenBlacklistService.isBlacklisted(token)) {`
  근거: src/main/java/com/waytoearth/service/auth/TokenBlacklistService.java:60 `Boolean exists = redisTemplate.hasKey(key);`
  근거: src/main/java/com/waytoearth/service/running/RunningServiceImpl.java:185 `RunningRecord record = runningRecordRepository.findBySessionIdWithLock(request.getSessionId())`
[미확정] completeRunning이 DB 커넥션을 잡은 채 RunningWeatherClient의 Thread.sleep(4000)을 호출해, 동시 요청이 풀(3개)을 점유하고 나머지 요청이 커넥션 획득에 실패한다.
  핵심 메커니즘은 코드상 맞다: 클래스 전체 @Transactional 아래 sleep이 커넥션 획득 뒤에 있다. 하지만 "동시 요청 3개가 풀을 점유"는 덤프에서 sleep 스레드가 1개뿐이고, DB에는 열린 트랜잭션이 1개뿐이라 개수 세부가 맞지 않는다.
[미확정] 비동기 완료 이벤트 경로(CrewStatOutboxProcessor)가 커넥션을 오래 쥐고 있어 풀이 고갈되었고, 러닝 완료 요청은 그 여파로 대기한다.
  스레드 덤프 3회에 outbox 처리 스레드가 없고, 대기 중인 요청은 completeRunning의 4초 sleep이다. 하지만 outbox 경로가 커넥션을 오래 쥐는지, 이 sleep이 트랜잭션 안인지 증거가 없어 판정할 수 없다.

### G019
[요약]
HikariPool(최대 3개) 연결 고갈로 요청이 DB 연결을 얻지 못해 실패, 15:45:52부터 반복
[원인 후보]
러닝 완료(completeRunning)가 잠금 조회 후 날씨 호출(Thread.sleep 4000ms) 동안 DB 연결을 붙잡고 있을 가능성. 스레드 덤프에서 해당 위치가 3회 중 3회 관찰됨
연결 풀 3개가 active=3, idle=0으로 모두 점유되어 새 요청이 대기. 평소 사용 2개, 평균 응답 0.024초에서 최대 2.02초로 증가
DB 잠금 경합은 근거 없음: 알림 직후와 평소 주기 구간 모두에서 잠금 대기 0건 확인
[가설 검증]
[추정] completeRunning이 DB 연결을 쥔 채 RunningWeatherClient.attachWeather의 4초 sleep을 실행해, 3개뿐인 Hikari 풀이 고갈됨
  completeRunning은 클래스 레벨 @Transactional 안에서 185행 잠금 조회 뒤 188행에서 4초 sleep을 실행한다. 연결은 조회 시점부터 트랜잭션이 끝날 때까지 유지되고, 덤프의 sleep 스레드와 total=3 active=3 로그가 이를 뒷받침한다. 반박 근거는 없다.
  근거: 스레드 덤프 `at com.waytoearth.service.running.RunningWeatherClient.requestWeatherApi(RunningWeatherClient.java:1…`
  근거: src/main/java/com/waytoearth/service/running/RunningServiceImpl.java:44 `@Transactional`
  근거: src/main/java/com/waytoearth/service/running/RunningServiceImpl.java:185 `RunningRecord record = runningRecordRepository.findBySessionIdWithLock(request.getSessionId())`
[미확정] 풀 고갈은 트래픽 증가가 아니라 sleep 추가로 요청당 연결 점유 시간이 늘어난 결과이므로, 연결 점유 요청 수와 동시성을 확인해야 함
  completeRunning의 sleep 중 연결 점유는 메커니즘상 맞아 보이나, sleep이 트랜잭션 안인지 확인되지 않았다. start 경로의 대기 스레드가 연결을 쥐는지도 불명이다.
[반박] findBySessionIdWithLock으로 잡은 running_record 행 잠금이 sleep 동안 유지되어, 같은 세션을 다루는 요청이 잠금을 기다리며 연결을 계속 점유함
  가설의 핵심인 행 잠금 대기가 관찰되지 않았다. 알림 직후와 장애 구간 모두 잠금 대기 0건이다. sleep 중인 스레드는 보이지만 같은 세션을 기다리는 요청은 없다.

### G029
[요약]
러닝 완료 요청에서 DB 커넥션 풀(3개) 고갈로 1500ms 타임아웃 후 500 오류 발생
[원인 후보]
completeRunning이 잠금 조회 후 attachWeather()의 4초 sleep에서 대기(덤프 3회 확인). 트랜잭션이 그 동안 커넥션을 쥐는지는 로그로 미확인
커넥션 풀 3개가 모두 사용 중(active=3, idle=0), 대기 요청 최대 1, 타임아웃 에러 약 20건. 커넥션 점유 시간이 길어진 것이 주요 요인으로 보임
[가설 검증]
[추정] 러닝 완료 요청(completeRunning)이 DB 연결을 쥔 채 날씨 호출의 Thread.sleep(4초)을 기다려, 연결이 오래 묶이고 풀(max 3)이 고갈된다.
  completeRunning은 클래스 레벨 @Transactional 안에서 잠금 조회(185행) 후 날씨 sleep(188행)을 한다. sleep 중인 스레드, 풀 active=3, 열린 트랜잭션 1개가 이를 뒷받침한다. 나머지 2개 연결의 점유 주체는 확인되지 않았다.
  근거: src/main/java/com/waytoearth/service/running/RunningServiceImpl.java:185 `RunningRecord record = runningRecordRepository.findBySessionIdWithLock(request.getSessionId())`
  근거: src/main/java/com/waytoearth/service/running/RunningWeatherClient.java:17 `Thread.sleep(4000);`
  근거: 로그 `HikariPool-1 - Connection is not available, request timed out after 1500ms (total=3, active=3, idle=…`
[미확정] 풀 최대 크기 설정(3)이 현재 정상 요청량과 연결 점유 시간에 비해 작게 잡혀 있어 평소에도 여유가 없다.
  풀 고갈(total=3, 대기 1)은 확인되지만, 평소에도 여유가 없다는 세부는 평소 사용 2/3, 대기 0과 어긋난다. 4초 sleep이 연결을 점유하는지와 풀 크기 자체가 원인인지는 아직 확정할 수 없다.

### G035
[요약]
DB 커넥션 풀(HikariPool-1, 3개)이 고갈되어 요청이 1500ms 후 실패하고 응답 지연과 5xx가 발생함
[원인 후보]
completeRunning이 날씨 API 호출(4초 sleep) 중 커넥션을 붙잡고 있는 것으로 보임. 덤프 3회 모두 같은 위치 확인. 트랜잭션 범위는 로그에 없음
RunningController.start 스레드가 park 상태로 커넥션을 기다리는 것으로 보이나, 호출 경로와 대기 원인은 로그로 확인되지 않음
풀 크기 3이 부하에 비해 부족할 가능성. 평소 사용 2, 최근 최대 3으로 한도에 도달함. 원인 확정에는 추가 확인이 필요함
[가설 검증]
[추정] 러닝 완료 처리가 DB 커넥션을 쥔 채 4초 sleep을 하면서 3개짜리 Hikari 풀이 고갈되고, 다른 요청이 커넥션을 기다리다 타임아웃된다.
  completeRunning은 클래스 레벨 @Transactional 안에서 락 조회(185행)로 커넥션을 잡은 뒤 188행에서 4초 sleep한다. 스레드 덤프와 풀 3/3 고갈 로그가 이 경로와 일치한다.
  근거: src/main/java/com/waytoearth/service/running/RunningServiceImpl.java:185 `RunningRecord record = runningRecordRepository.findBySessionIdWithLock(request.getSessionId())`
  근거: src/main/java/com/waytoearth/service/running/RunningWeatherClient.java:17 `Thread.sleep(4000);`
  근거: 스레드 덤프 `■ 스레드 최대 1개, 3번 중 3번 관찰: TIMED_WAITING, 지금 위치 java.lang.Thread.sleep0`
[미확정] start 엔드포인트 스레드가 Hikari 커넥션을 기다리며 park 상태이고, 풀 고갈의 대기 측 증상이다(원인은 complete 쪽 점유).
  complete 쪽 4초 sleep은 보이지만 커넥션을 쥔 스레드를 확인하지 못했고, start 스레드 덤프에 Hikari 대기 프레임이 없다. 반박 조건(recheck thread)도 읽지 못했다.
