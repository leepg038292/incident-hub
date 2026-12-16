# 장애 blocked_b
실제 원인: RunningBadgeCache.refresh()가 전역 잠금을 쥔 채 4초 기다려, 러닝 완료 요청이 줄을 선다.

### G001
[요약]
러닝 완료 API 응답 지연(5xx·에러 로그 없음): 요청이 RunningBadgeCache 락에서 대기
[원인 후보]
RunningBadgeCache.refresh()가 static LOCK 안에서 reload()의 Thread.sleep(4000)을 실행해 완료 요청이 직렬화됨. BLOCKED 스레드와 평균 응답 최대 6.1초가 이와 맞음(커밋 8af6226에서 도입).
요청량 증가가 아닌 요청당 고정 지연으로 보임: 초당 요청 수, CPU, 힙, DB 연결, GC는 평소 수준이고 DB 잠금 대기도 조회 시점에 없었음.
[가설 검증]
[추정] 커밋 8af6226이 /complete 요청마다 전역 static LOCK 안에서 4초 sleep하는 RunningBadgeCache.refresh를 호출해, 요청들이 한 줄로 직렬화되어 응답이 밀린다.
  커밋 8af6226이 /complete마다 static LOCK 안에서 4초 sleep을 넣었고, 덤프에서 여러 스레드가 이 LOCK에 막히고 잠금 보유 스레드는 sleep 중이다. 반박 조건(다른 monitor 대기, sleep 아닌 보유자)은 보이지 않는다.
  근거: 스레드 덤프 `■ 스레드 최대 20개, 3번 중 3번 관찰: BLOCKED, 지금 위치 com.waytoearth.service.running.RunningBadgeCache.refresh`
  근거: 스레드 덤프 `이 잠금을 쥔 스레드 http-nio-0.0.0.0-8080-exec-13: TIMED_WAITING, 지금 위치 java.lang.Thread.sleep0`
  근거: src/main/java/com/waytoearth/service/running/RunningBadgeCache.java:19 `Thread.sleep(4000);`
[추정] DB가 원인이 아니라 앱 내부 synchronized 대기가 응답 지연을 만든다. DB 잠금이나 연결 대기는 이 장애의 원인이 아니다.
  BLOCKED 스레드가 synchronized(LOCK) 진입에서 대기하고, 잠금 보유 스레드는 Thread.sleep(4000)에 있다. 알림 시점 DB에는 잠금·연결 대기가 없어 DB는 원인이 아니라는 가설과 맞는다. 반박 조건인 DB 호출 내부 BLOCKED는 없다.
  근거: 스레드 덤프 `■ 스레드 최대 20개, 3번 중 3번 관찰: BLOCKED, 지금 위치 com.waytoearth.service.running.RunningBadgeCache.refresh`
  근거: 스레드 덤프 `이 잠금을 쥔 스레드 http-nio-0.0.0.0-8080-exec-13: TIMED_WAITING, 지금 위치 java.lang.Thread.sleep0`
  근거: 지표 `자바 잠금(synchronized)에 막힌 스레드 수: 평소 0, 15:42:16부터 올라 최대 18`
[미확정] 커밋 8af6226 배포 이후 /complete의 synchronized 대기가 쌓였을 가능성이 높으며, 배포 시점과 지연 시작 시점이 맞는지 확인이 필요하다.
  synchronized 대기 메커니즘은 코드와 스레드 덤프로 확인된다. 하지만 8af6226 배포 시각은 증거에 없고, 15:35:59 기동 로그와 15:42 지연 시작의 연결도, /complete 호출 빈도도 확인되지 않았다.

### G004
[요약]
러닝 완료 API 응답 지연: RunningBadgeCache 정적 잠금 대기로 평균 응답 최대 6.1초
[원인 후보]
RunningBadgeCache.refresh()가 static 잠금 안에서 Thread.sleep(4000)을 실행해 요청이 직렬화됨. 스레드 덤프에서 다수 스레드가 LOCK에 BLOCKED, exec-13이 보유 중.
complete 요청마다 잠금을 4초 점유하므로 처리량 상한은 약 0.25건/초. 초당 요청 수는 평소 수준이지만 complete 호출 수는 로그에 없어 미확인. DB 잠금·연결 대기는 알림 직후 0건이라 근거 없음.
[가설 검증]
[추정] 최근 커밋이 러닝 완료 요청마다 전역 static 락 안에서 긴 sleep을 실행하게 만들어, 요청들이 한 줄로 직렬화되며 응답이 느려졌다.
  BLOCKED 스레드가 refresh의 synchronized(LOCK) 진입에서 기다리고, 잠금 보유자는 sleep(4000) 중이다. 평소 synchronized 대기는 0이었다. 반박 조건에 해당하지 않는다. 배포 시각은 확인하지 못했다.
  근거: 스레드 덤프 `■ 스레드 최대 20개, 3번 중 3번 관찰: BLOCKED, 지금 위치 com.waytoearth.service.running.RunningBadgeCache.refresh`
  근거: 스레드 덤프 `이 잠금을 쥔 스레드 http-nio-0.0.0.0-8080-exec-13: TIMED_WAITING, 지금 위치 java.lang.Thread.sleep0`
  근거: src/main/java/com/waytoearth/service/running/RunningBadgeCache.java:19 `Thread.sleep(4000);`
[반박] 느려진 요청들이 DB 잠금이나 DB 연결 대기 때문에 멈춰 있다는 가설. 스레드 덤프의 BLOCKED 대기 대상이 DB가 아님을 확인하는 대조 가설이다.
  알림 직후 DB에 잠금 대기 트랜잭션이 0개였고, DB 연결 대기 요청도 0이었다. BLOCKED 스레드는 DB가 아니라 RunningBadgeCache.refresh의 자바 synchronized 대기다. 반박 조건에 해당한다.

### G008
[요약]
러닝 완료 API 응답 지연: RunningBadgeCache 정적 잠금 대기가 원인으로 보임 (5xx 없음)
[원인 후보]
RunningBadgeCache.reload()의 Thread.sleep(4000)이 static LOCK 안에서 실행돼 /complete 요청이 전역 직렬화됨. 덤프상 exec-13이 잠금을 쥔 채 sleep 중이고 다른 스레드는 BLOCKED, 잠금 대기 스레드 최대 18개
최근 커밋 8af6226(2026-12-14)이 complete 핸들러에 refresh() 호출을 추가함. 배포 시각은 로그에 없어 지연 시작 시점과의 연관은 확인하지 못함
DB 원인 가능성은 낮음: 잠금 대기 0, 연결 대기 0, 사용 연결 2~3. 요청 수·CPU·GC·에러 로그도 평소 수준이라 부하 증가보다 잠금 대기로 보임
[가설 검증]
[추정] 커밋 8af6226이 complete 요청마다 static 전역 락 안에서 4초 sleep하는 refresh()를 넣어, 요청들이 락 뒤에서 직렬로 대기한다.
  락 보유 스레드가 4초 sleep 중이고 여러 스레드가 같은 synchronized(LOCK)에서 BLOCKED다. 배포 코드도 덤프 줄 74의 refresh 호출과 일치해 반박 조건에 걸리지 않는다.
  근거: 스레드 덤프 `■ 스레드 최대 20개, 3번 중 3번 관찰: BLOCKED, 지금 위치 com.waytoearth.service.running.RunningBadgeCache.refresh`
  근거: 스레드 덤프 `이 잠금을 쥔 스레드 http-nio-0.0.0.0-8080-exec-13: TIMED_WAITING, 지금 위치 java.lang.Thread.sleep0`
  근거: src/main/java/com/waytoearth/controller/v1/running/RunningController.java:74 `com.waytoearth.service.running.RunningBadgeCache.refresh();`
[반박] refresh()는 complete 말고 다른 경로에서도 같은 전역 락을 잡아, 락 대기가 요청 흐름 전체로 퍼진다.
  refresh()를 부르는 곳은 RunningController.complete 하나뿐이다(검색 결과 전체). 가설의 "다른 경로에서도 같은 락을 잡는다"는 반박 조건에 해당한다. 스레드 덤프의 대기도 모두 complete 경로다.

### G031
[요약]
러닝 완료 API 응답 지연: RunningBadgeCache 전역 잠금 대기로 평균 응답 시간 최대 6.1초
[원인 후보]
RunningBadgeCache.refresh()가 static synchronized(LOCK) 안에서 Thread.sleep(4000)을 실행하고, /complete 요청마다 호출되어 모든 요청이 한 줄로 대기함. 덤프에서 BLOCKED 스레드가 같은 잠금을 기다리는 것을 확인.
자바 잠금 대기 스레드 수가 15:40:58부터 최대 18까지 올랐고, 평균 응답 시간도 15:41:13부터 최대 6.112초로 올라 잠금 대기와 시기가 맞음.
커밋 8af6226에서 추가된 호출이 원인으로 보이나, 운영에 배포된 코드와 실제 sleep 값은 로그로 확인되지 않음. DB 잠금·연결, CPU, GC 지표는 평소 수준이라 이 쪽 원인은 약함.
[가설 검증]
[미확정] 러닝 완료 요청마다 static synchronized 락 안에서 4초 sleep이 실행되어, 같은 락을 기다리는 스레드가 쌓이면서 API 응답이 지연된다.
  인용한 근거를 확인하지 못함
[반박] BLOCKED 스레드 증가와 응답 지연은 refresh 락이 아니라 완료 처리 뒤쪽의 DB 잠금 대기 때문이다.
  스레드 덤프 3회 모두 BLOCKED가 refresh의 synchronized(LOCK)에 있고, 잠금 보유 스레드는 reload의 sleep에서 대기 중이다. synchronized 대기 스레드도 15:40:58부터 올랐다. DB 잠금 대기는 관찰되지 않았다.

### G032
[요약]
러닝 완료 API 응답이 느려져 synchronized 잠금 대기 스레드가 쌓임 (5xx 없음)
[원인 후보]
RunningBadgeCache.refresh()가 static LOCK으로 직렬화되고 reload()가 Thread.sleep(4000)을 수행함. complete 요청이 잠금을 줄지어 기다리며, 잠금 대기 스레드 최대 18개·평균 응답 최대 6.1초와 시점이 맞음.
커밋 8af6226(2026-12-14)이 complete 요청 처리에 refresh() 호출을 추가함. 배포 시각과 장애 시작 시각의 직접 관계는 로그로 확인되지 않음.
초당 HTTP 요청 수는 평소 수준이라 트래픽 증가보다 잠금 대기 누적이 원인일 가능성이 있음. 다만 complete 호출 횟수는 지표에 없어 확인되지 않음.
[가설 검증]
[확정] RunningBadgeCache.refresh가 static 락 안에서 sleep을 하며, /complete 요청마다 이 호출을 거쳐 요청들이 같은 락 뒤에서 직렬로 대기한다.
  알림 직후 덤프 3회 모두 BLOCKED 스레드가 refresh에 있고, 잠금 보유 스레드는 reload의 sleep에 있다. 자바 잠금 대기 최대 18이 같은 시점에 올랐다. 다만 덤프의 BLOCKED 줄은 13행이라 소스의 synchronized 12행과 차이가 있다.
  근거: 지표 `자바 잠금(synchronized)에 막힌 스레드 수: 평소 0, 15:41:35부터 올라 최대 18`
  근거: 스레드 덤프 `이 잠금을 쥔 스레드 http-nio-0.0.0.0-8080-exec-13: TIMED_WAITING, 지금 위치 java.lang.Thread.sleep0`
  근거: src/main/java/com/waytoearth/controller/v1/running/RunningController.java:74 `com.waytoearth.service.running.RunningBadgeCache.refresh();`
[반박] 요청 유입이 평소보다 늘어 /complete 호출이 락 대기열에 쌓였고, 그 결과 응답 시간이 올랐다.
  15:43 재확인에서도 초당 HTTP 요청 수가 평소 수준이라 유입 증가라는 전제와 어긋난다. 실제 원인은 /complete가 4초 sleep하는 전역 잠금을 직렬로 기다린 것으로 보인다.
