# 장애 blocked_b
실제 원인: RunningBadgeCache.refresh()가 전역 잠금을 쥔 채 4초 기다려, 러닝 완료 요청이 줄을 선다.

### G008
[요약]
러닝 완료 API(/v1/running/complete) 응답이 느려짐. 평균 응답 시간 최대 6.1초, 5xx 없음.
[원인 후보]
RunningBadgeCache.refresh()의 static 잠금을 reload()가 sleep(4000)으로 쥐고 있어 complete 요청이 줄 서서 대기함. 잠금 대기 스레드 최대 18개가 덤프와 일치.
DB 쪽 원인은 근거 없음: 잠금 대기·열린 트랜잭션·DB 연결 대기가 모두 0이고 연결 수는 평소 수준. 요청량, CPU, 힙도 평소와 같아 트래픽 급증 근거도 없음.
커밋 8af6226이 complete 진입부에 refresh() 호출을 추가함. 배포 시각이 로그에 없어 이 변경이 장애 시작 시점과 맞는지는 미확인.
[가설 검증]
[추정] 커밋 8af6226이 /complete 요청마다 전역 static LOCK의 synchronized 안에서 Thread.sleep(4000)을 실행해, 완료 요청이 한 줄로 직렬화되어 응답이 수 초에서 수십 초로 늘어남.
  알림 직후 스레드 덤프에서 다수 스레드가 refresh의 synchronized 대기(BLOCKED)이고, 잠금 보유 스레드는 sleep 중이다. 커밋이 /complete에 refresh 호출을 추가했다. 응답 시간 상승과 synchronized 대기 증가 시점도 일치한다. "수십 초"는 직접 관찰되지 않았다(평…
  근거: 스레드 덤프 `■ 스레드 최대 20개, 3번 중 3번 관찰: BLOCKED, 지금 위치 com.waytoearth.service.running.RunningBadgeCache.refresh`
  근거: 스레드 덤프 `이 잠금을 쥔 스레드 http-nio-0.0.0.0-8080-exec-13: TIMED_WAITING, 지금 위치 java.lang.Thread.sleep0`
  근거: src/main/java/com/waytoearth/service/running/RunningBadgeCache.java:19 `Thread.sleep(4000);`
[반박] 23:13:53부터 monitor 대기가 늘고 23:14:08부터 평균 응답이 오른 시점이 8af6226 배포 시점과 맞아, 이 커밋의 배포가 장애를 시작시킨 배포 변경임.
  기각 조건에 해당한다. 로그상 이 코드를 실행하는 프로세스는 23:07:25에 시작했고, 장애 잠금 대기는 23:13:53에 시작했다. 커밋 8af6226은 배포 시각이 23:13:53 이전이다.

### G016
[요약]
러닝 완료 API(/complete) 응답 지연: RunningBadgeCache 정적 락 대기로 평균 응답 최대 6.1초
[원인 후보]
RunningBadgeCache.refresh()의 static 락 안에서 reload()가 Thread.sleep(4000)을 실행 중. 스레드 덤프 3회 모두 같은 락 대기 구조가 보이고, synchronized 대기 스레드는 평소 0에서 최대 18까지 증가함.
/complete 요청이 이 락을 거치며 직렬화되어 대기가 쌓임. 커밋 8af6226에서 complete()에 refresh() 호출이 추가됨. 초당 요청 수는 평소 수준이라 부하 증가가 원인은 아닌 것으로 보임.
DB 잠금 대기와 커넥션 대기는 알림 직후 한 번 조회했을 때 0이었음. 주원인이 아님을 시사하지만 조회가 한 번뿐이라 완전한 배제는 어려움.
[가설 검증]
[확정] 커밋 8af6226이 /v1/running/complete 요청 경로에 전역 static 락과 4초 sleep이 든 RunningBadgeCache.refresh()를 넣어, 완료 요청이 직렬화되며 응답이 지연됨.
  스레드 덤프에서 complete()의 RunningController.java:74 호출 경로로 LOCK을 기다리는 스레드가 반복 관찰되고, 잠금을 쥔 스레드는 reload의 sleep에 있다. 반박 조건(refresh 미호출, 다른 잠금 대기)은 나타나지 않았다.
  근거: 스레드 덤프 `■ 스레드 최대 20개, 3번 중 3번 관찰: BLOCKED, 지금 위치 com.waytoearth.service.running.RunningBadgeCache.refresh`
  근거: src/main/java/com/waytoearth/controller/v1/running/RunningController.java:74 `com.waytoearth.service.running.RunningBadgeCache.refresh();`
  근거: src/main/java/com/waytoearth/service/running/RunningBadgeCache.java:19 `Thread.sleep(4000);`
[반박] 완료 경로의 크루 통계 outbox 처리(crew_stat_update_outbox)나 DB 쪽 경합이 응답을 늦추고, 캐시 락은 부차적인 현상임.
  DB 잠금 대기·열린 트랜잭션·DB 연결 대기가 모두 0이고, synchronized에 막힌 스레드가 RunningBadgeCache.refresh의 LOCK을 기다린다. 반박 조건에 해당하며 원인은 캐시 락이다.

### G025
[요약]
러닝 완료 API(/v1/running/complete) 응답이 느려짐, 전역 락 대기가 원인으로 보임
[원인 후보]
RunningBadgeCache.refresh()가 static LOCK을 잡은 채 reload()에서 Thread.sleep(4000)을 실행함. 스레드 덤프 3회 모두 다른 요청 스레드가 BLOCKED이고, 잠금 막힘 스레드가 최대 18개임
refresh() 호출은 커밋 8af6226(2026-12-14, '러닝 완료 처리 보완')에서 complete에 추가됨. 응답 지연 시작(23:02:09)과 잠금 대기 증가(23:01:54) 시점은 비슷하지만, 배포 시각은 로그에 없어 인과는 추정임
[가설 검증]
[추정] /running/complete 경로의 RunningBadgeCache.refresh가 static 잠금(LOCK) 안에서 4초 sleep을 해서, 요청들이 한 줄로 대기하며 응답 지연이 생긴다.
  스레드 덤프에서 refresh의 synchronized 대기 스레드가 3번 모두 관찰되고, 잠금 보유 스레드가 reload의 sleep(4000)에 있다. 자바 잠금 대기 지표도 23:01:54부터 최대 18까지 올랐다. refresh 호출처는 /complete 하나뿐이다.
  근거: 스레드 덤프 `■ 스레드 최대 20개, 3번 중 3번 관찰: BLOCKED, 지금 위치 com.waytoearth.service.running.RunningBadgeCache.refresh`
  근거: 스레드 덤프 `이 잠금을 쥔 스레드 http-nio-0.0.0.0-8080-exec-13: TIMED_WAITING, 지금 위치 java.lang.Thread.sleep0`
  근거: 지표 `자바 잠금(synchronized)에 막힌 스레드 수: 평소 0, 23:01:54부터 올라 최대 18`
[추정] sleep 4초가 있는 잠금은 /complete 요청 하나마다 전체 직렬화를 만들어, 요청량이 평소와 같아도 완료 요청의 큐가 쌓여 평균 응답 시간이 6초까지 오른다.
  잠금을 기다리는 스레드가 모두 /complete(RunningController.java:74)에서 나왔고, 잠금을 쥔 스레드는 4초 sleep 중이다. 자바 잠금 대기와 평균 응답 시간 상승이 같은 시각대에 맞는다. /complete 전용 요청 수는 측정되지 않았고 전체 요청 수는 평소 수준이다.
  근거: 스레드 덤프 `■ 스레드 최대 20개, 3번 중 3번 관찰: BLOCKED, 지금 위치 com.waytoearth.service.running.RunningBadgeCache.refresh`
  근거: src/main/java/com/waytoearth/service/running/RunningBadgeCache.java:19 `Thread.sleep(4000);`
  근거: 지표 `평균 응답 시간(초): 평소 0.024, 23:02:09부터 올라 최대 6.112`
[반박] 잠금 대기의 원인이 아니라 DB나 외부 호출 지연이 먼저 일어나 요청이 쌓였고, 잠금 경합은 결과일 뿐이다.
  잠금을 쥔 스레드는 DB가 아니라 RunningBadgeCache.reload의 Thread.sleep(4000)에서 대기 중이고, 이 잠금은 completeRunning(DB 호출) 이전인 74줄에서 잡힌다. DB 지연이 먼저라는 설명과 어긋난다.

### G035
[요약]
러닝 완료 API(/v1/running/complete) 응답 지연: 평균 응답 시간 평소 0.024초에서 최대 6.1초로 상승
[원인 후보]
RunningBadgeCache.refresh()가 static 잠금(synchronized) 안에서 reload()의 Thread.sleep(4000)을 실행해 /complete 요청이 잠금에서 직렬 대기. 자바 잠금 대기 스레드가 23:16:05부터 올라 최대 18개, 덤프에서 BLOCKED 스레드 3회 관찰. 커밋 8af6226에서 추가됨
응답 시간 상승(23:16:20부터)과 잠금 대기 증가가 같은 시간대(23:16경)에 나타남. 두 시점 차이는 지표 평균 구간 때문에 순서를 단정할 수 없음
DB 잠금 대기·DB 연결 대기, 5xx, 에러 로그, CPU·힙·GC 지표는 평소 수준이라 로그상 이들이 원인이라는 근거는 없음
[가설 검증]
[추정] 커밋 8af6226이 넣은 RunningBadgeCache.refresh의 static 락 안에서 4초 sleep이 돌아, /v1/running/complete 요청이 한 줄로 직렬화되어 BLOCKED 스레드가 쌓였다.
  BLOCKED 스레드 3번 관찰이 모두 refresh 13행(synchronized)에서 막혔고, 잠금 보유 스레드는 4초 sleep 중이다. 커밋 8af6226이 넣은 코드다. 반박 위치의 BLOCKED는 없다.
  근거: 스레드 덤프 `■ 스레드 최대 20개, 3번 중 3번 관찰: BLOCKED, 지금 위치 com.waytoearth.service.running.RunningBadgeCache.refresh`
  근거: 스레드 덤프 `이 잠금을 쥔 스레드 http-nio-0.0.0.0-8080-exec-13: TIMED_WAITING, 지금 위치 java.lang.Thread.sleep0`
  근거: src/main/java/com/waytoearth/service/running/RunningBadgeCache.java 변경 내역 `+ Thread.sleep(4000);`
[반박] refresh를 complete 밖의 경로(스케줄러 등)도 부르고 있어, 그 경로가 같은 static 락을 오래 쥐어 complete 요청이 밀린다.
  RunningBadgeCache.refresh 호출은 검색상 RunningController.complete 한 곳뿐이다. 잠금을 쥔 스레드도 스케줄러가 아니라 complete 요청 스레드(exec-13)다. 반박 조건에 해당한다.
[반박] 느린 원인이 락이 아니라 완료 처리 후의 DB 경로(crew_stat_update_outbox, running_record 쓰기)라서 응답이 느린 것일 수 있다.
  알림 직후 스레드 3회 모두 BLOCKED 위치가 RunningBadgeCache.refresh이고, 잠금 보유 스레드는 4초 sleep 중이다. 완료 처리 DB 경로 이전에서 막혀 있어 DB 경로가 원인이라는 가설과 어긋난다.

### G041
[요약]
API 평균 응답 시간이 최대 6.1초로 올랐고, 러닝 완료 요청이 static 잠금 대기에 막힌 것으로 보임(5xx 없음).
[원인 후보]
RunningBadgeCache.refresh()가 static LOCK 안에서 reload()의 Thread.sleep(4000)을 호출함. 덤프에서 잠금 보유 스레드는 sleep 중이고, BLOCKED 스레드는 최대 18개.
최근 커밋 8af6226이 complete()에 refresh() 호출을 추가함. 배포 시점과 장애 시작(23:03 전후)이 맞는지는 로그로 확인되지 않음.
[가설 검증]
[확정] 커밋 8af6226이 /complete 경로에 전역 static 락 + Thread.sleep(4000)을 넣어, 모든 러닝 완료 요청이 4초씩 직렬화되어 응답이 지연된다.
  스레드 덤프에서 refresh의 synchronized(LOCK) 대기(BLOCKED)와 잠금 보유 스레드의 reload sleep이 관찰됨. /complete가 refresh를 호출함. 덤프 줄 번호가 HEAD와 같아 배포 빌드도 같은 코드로 보임.
  근거: 스레드 덤프 `■ 스레드 최대 20개, 3번 중 3번 관찰: BLOCKED, 지금 위치 com.waytoearth.service.running.RunningBadgeCache.refresh`
  근거: src/main/java/com/waytoearth/service/running/RunningBadgeCache.java:19 `Thread.sleep(4000);`
  근거: src/main/java/com/waytoearth/controller/v1/running/RunningController.java:74 `com.waytoearth.service.running.RunningBadgeCache.refresh();`
[반박] 23:03경 배포 또는 재기동으로 이 sleep 코드가 처음 운영에 올라갔고, 그 전에는 같은 경로가 빨랐을 것이다(배포 시점이 지연 시작과 맞물림).
  기동 로그는 22:56:43이고 23:03 재기동 기록이 없어, 배포·재기동이 23:03 지연의 원인이라는 가설과 어긋난다. sleep이 락을 잡는 구조는 스레드 덤프로 확인된다.

### G052
[요약]
러닝 완료(/v1/running/complete) API 응답이 지연됨. 5xx는 관찰되지 않음
[원인 후보]
complete 요청 스레드가 RunningBadgeCache.refresh()를 동기 호출하고, 그 안의 static 락을 잡은 채 reload()가 Thread.sleep(4000)을 실행. 요청이 락에서 직렬 대기함
synchronized 대기 스레드 최대 18개(23:11:51부터), 평균 응답 시간 최대 6.1초(23:12:06부터)가 함께 올랐음. DB 잠금·DB 연결 대기, CPU, GC는 평소 수준
최근 커밋 8af6226에서 추가된 코드. 배포 시점과 장애 시점을 대조한 로그는 없어 원인으로 확정할 수는 없음
[가설 검증]
[추정] 커밋 8af6226이 /complete 요청마다 전역 static 락(RunningBadgeCache.LOCK) 안에서 4초 sleep을 실행하게 만들어, 요청이 직렬화되며 대기 스레드가 쌓였다.
  스레드 덤프에서 exec-13이 static LOCK을 쥔 채 sleep 중이고 18개 스레드가 그 락에 막혀 있다. 코드도 /complete마다 4초 sleep을 락 안에서 실행한다. 반박 조건(외부 호출자, 4초 내 해제 기록)은 찾지 못했고, 배포 시각은 미확인이다.
  근거: src/main/java/com/waytoearth/service/running/RunningBadgeCache.java:12 `synchronized (LOCK) {`
  근거: src/main/java/com/waytoearth/service/running/RunningBadgeCache.java:19 `Thread.sleep(4000);`
  근거: 지표 `자바 잠금(synchronized)에 막힌 스레드 수: 평소 0, 23:11:51부터 올라 최대 18`
[추정] /complete 호출이 전체 트래픽의 큰 비중이면 1건당 4초 점유로 큐가 빠르게 커져 평균 응답 시간이 6초까지 오른 것이다. 전체 요청률이 평소 수준이어도 이 경로 비율이 높으면 성립한다.
  /complete 경로의 스레드가 RunningBadgeCache 잠금에서 BLOCKED이고, 잠금 보유자는 4초 sleep 중이다. 잠금에 막힌 스레드가 최대 18개이고 응답 시간이 6초까지 올랐다. /complete 비율은 직접 세지 못했다.
  근거: 스레드 덤프 `■ 스레드 최대 20개, 3번 중 3번 관찰: BLOCKED, 지금 위치 com.waytoearth.service.running.RunningBadgeCache.refresh`
  근거: src/main/java/com/waytoearth/service/running/RunningBadgeCache.java:19 `Thread.sleep(4000);`
  근거: 지표 `자바 잠금(synchronized)에 막힌 스레드 수: 평소 0, 23:11:51부터 올라 최대 18`

### G100
[요약]
러닝 완료 요청이 정적 락 대기로 지연됨 (평균 응답 시간 최대 6.1초, 5xx 없음)
[원인 후보]
커밋 8af6226: 완료 요청마다 refresh()가 static 락을 잡고 reload()에서 4초 sleep함. 덤프에 synchronized 대기 스레드 최대 18개
락 직렬화로 완료 처리량이 최대 약 0.25건/초로 묶여 대기가 쌓였을 가능성. 전체 요청 수는 평소 수준이라 트래픽 급증은 아님
DB 잠금 대기, 연결 대기, CPU, GC는 평소 수준이라 DB나 리소스 고갈 근거는 없음 (알림 직후 1회 조회 기준)
[가설 검증]
[추정] RunningBadgeCache.refresh가 전역 static 락 안에서 4초 sleep을 하고, 8af6226 이후 모든 /complete 요청이 이를 거쳐 요청이 직렬화되었다.
  스레드 덤프에서 BLOCKED 스레드들이 refresh 13행 락을 기다리고, 락 보유 스레드 exec-13이 reload의 sleep 중이다. 자바 잠금 대기 스레드 수도 23:00:11부터 올랐다. 반박 조건에 해당하는 증거는 없다.
  근거: 스레드 덤프 `이 잠금을 쥔 스레드 http-nio-0.0.0.0-8080-exec-13: TIMED_WAITING, 지금 위치 java.lang.Thread.sleep0`
  근거: src/main/java/com/waytoearth/service/running/RunningBadgeCache.java:19 `Thread.sleep(4000);`
  근거: src/main/java/com/waytoearth/controller/v1/running/RunningController.java:74 `com.waytoearth.service.running.RunningBadgeCache.refresh();`
[미확정] /complete 요청이 직렬 처리 용량(4초에 1건, 약 0.25/s)을 넘게 들어와 대기열이 쌓였고, 이 트래픽 증가가 방아쇠일 수 있다.
  직렬화 병목(4초 sleep을 잡은 정적 잠금)은 코드와 스레드 덤프로 확인된다. 그러나 /complete만의 요청량은 관찰되지 않았다. 전체 초당 요청은 평소 수준이라 증가 근거가 없다.

### G117
[요약]
러닝 완료 API(/v1/running/complete) 응답이 지연됨. 5xx는 없고 요청이 대기 중임.
[원인 후보]
RunningController.complete가 호출하는 RunningBadgeCache.refresh()가 static 전역 락 안에서 reload()의 Thread.sleep(4000)을 실행함. 스레드 덤프에서 BLOCKED 스레드가 3회 모두 관찰됨(자바 synchronized 대기 최대 18개).
이 호출은 커밋 8af6226(2026-12-14)에서 complete 경로에 추가됨. 평균 응답 시간은 23:13:07부터 올라 최대 6.112초였고, 시점이 이 변경과 맞아 보임. 다만 인과는 로그만으로 단정하지 않음.
[가설 검증]
[추정] 커밋 8af6226이 /complete 요청마다 RunningBadgeCache.refresh()를 넣었고, 이 static synchronized 락 안에서 Thread.sleep(4000)이 돌아 완료 요청이 직렬화되었다.
  complete 요청 스레드들이 refresh 락에서 BLOCKED이고, 락 보유 스레드는 reload의 sleep(4000)에서 3번 모두 관찰됨. 커밋 8af6226이 complete에 refresh를 추가. 다만 실제 코드는 static synchronized 메서드가 아니라 static LOCK의 synchronized 블록이다.
  근거: 스레드 덤프 `■ 스레드 최대 20개, 3번 중 3번 관찰: BLOCKED, 지금 위치 com.waytoearth.service.running.RunningBadgeCache.refresh`
  근거: 스레드 덤프 `이 잠금을 쥔 스레드 http-nio-0.0.0.0-8080-exec-13: TIMED_WAITING, 지금 위치 java.lang.Thread.sleep0`
  근거: src/main/java/com/waytoearth/controller/v1/running/RunningController.java 변경 내역 `+ com.waytoearth.service.running.RunningBadgeCache.refresh();`
[미확정] 락 대기 자체보다 refresh 호출이 요청 경로에 들어간 변경이 원인이며, 23:13:07부터 응답 시간이 오른 것은 이 변경이 배포된 뒤 완료 요청이 몰리며 대기열이 쌓인 결과다.
  핵심 원인(요청 경로의 synchronized+4초 sleep이 잠금 대기를 만듦)은 스레드 덤프와 코드가 지지한다. 다만 '완료 요청이 몰렸다'는 세부는 HTTP 요청 수가 평소 수준이라 맞지 않고, 배포 시점과 23:13 이전 /complete 호출 여부는 증거가 없다.

### G123
[요약]
러닝 완료 API 응답 지연: RunningBadgeCache 전역 잠금에서 요청이 대기 중
[원인 후보]
최근 커밋 8af6226이 러닝 완료 엔드포인트에 RunningBadgeCache.refresh()를 추가. 이 메서드는 static LOCK 안에서 Thread.sleep(4000)을 실행해 완료 요청이 하나씩 직렬 처리됨
덤프에서 exec-13이 잠금을 쥔 채 sleep 중이고 다른 스레드들이 BLOCKED. 자바 잠금 대기 스레드 최대 18개(평소 0)와 시점이 맞음
DB 잠금 대기, DB 연결 대기, CPU, GC, 5xx 지표는 평소 수준이라 DB나 자원 부족이 원인일 가능성은 로그상 낮음
[가설 검증]
[추정] 커밋 8af6226이 /complete 요청마다 static LOCK 안에서 4초 sleep을 넣어 요청이 직렬화되었고, 그 결과 BLOCKED 스레드와 응답 지연이 쌓였다.
  커밋 8af6226이 static LOCK 안 4초 sleep을 /complete에 넣었고, 덤프에서 잠금 보유 스레드가 sleep에 있으며 대기 스레드가 BLOCKED다. 반박 이력은 없다.
  근거: src/main/java/com/waytoearth/service/running/RunningBadgeCache.java 변경 내역 `+ Thread.sleep(4000);`
  근거: src/main/java/com/waytoearth/service/running/RunningBadgeCache.java:19 `Thread.sleep(4000);`
  근거: src/main/java/com/waytoearth/controller/v1/running/RunningController.java:74 `com.waytoearth.service.running.RunningBadgeCache.refresh();`
[미확정] BLOCKED 스레드는 전역 잠금 대기뿐 아니라 같은 /complete 안의 completeRunning 처리(DB 쓰기, outbox)도 응답을 늦춘다. 다만 DB 쪽 잠금은 관찰되지 않았다.
  알림 시점 덤프의 BLOCKED 대기는 모두 RunningBadgeCache.refresh이고 completeRunning 대기는 없어 반박 조건과 겹친다. 하지만 반박 조건은 다시 읽은 덤프를 요구하며 recheck는 읽지 못했다. completeRunning이 응답을 늦춘다는 증거도 없다.
[반박] 같은 LOCK을 쓰는 호출 경로가 RunningController.complete 말고도 더 있어, 잠금 점유 빈도가 예상보다 높다.
  RunningBadgeCache를 부르는 곳은 RunningController.complete 한 곳뿐이다. LOCK은 private이라 다른 경로가 같은 잠금을 쓸 수 없다. 가설이 틀렸다.

### G140
[요약]
러닝 완료 API 응답 지연: 전역 락 안의 4초 sleep으로 요청이 직렬화됨 (5xx 없음)
[원인 후보]
RunningController.complete가 RunningBadgeCache.refresh()를 동기 호출하고, static LOCK 안에서 reload()가 Thread.sleep(4000)을 실행함. 덤프에서 여러 스레드가 이 락에서 BLOCKED이고, 자바 잠금 대기 스레드는 최대 18개.
DB 잠금 대기, DB 연결 대기, 외부 호출 지연은 로그에서 관찰되지 않음(DB 잠금 0, 연결 수 평소 수준, 외부 호출 값 없음). 이 경로의 주원인으로 보기는 어려움.
[가설 검증]
[확정] /v1/running/complete 요청마다 RunningBadgeCache.refresh()가 static LOCK을 잡고 reload()의 Thread.sleep(4000)을 실행해, 요청들이 한 줄로 직렬화되며 응답이 지연된다. 자바 synchronized 대기…
  complete 요청은 항상 refresh()를 거치고, refresh는 static LOCK 안에서 4초 sleep한다. 잠금 대기 스레드가 refresh 13행에서 BLOCKED이고 잠금 보유 스레드가 sleep 중이라 직렬화 가설과 맞는다.
  근거: src/main/java/com/waytoearth/service/running/RunningBadgeCache.java:12 `synchronized (LOCK) {`
  근거: src/main/java/com/waytoearth/service/running/RunningBadgeCache.java:19 `Thread.sleep(4000);`
  근거: src/main/java/com/waytoearth/controller/v1/running/RunningController.java:74 `com.waytoearth.service.running.RunningBadgeCache.refresh();`
[반박] 러닝 완료 후 비동기 처리(crew_stat_update_outbox, crew_statistics)가 DB 쪽 잠금이나 커넥션을 오래 잡아 API 응답을 늦추고 있다.
  반박 조건 충족: 알림 직후 DB 잠금 대기 0, DB 연결 대기 0이다. 막힌 스레드는 DB가 아니라 RunningBadgeCache의 자바 synchronized 잠금에서 4초 sleep을 기다린다.
[반박] CPU, GC, 힙, 요청량 같은 자원 포화나 트래픽 급증이 원인이라는 가설은 지표로 보면 맞지 않는다.
  요청량, CPU, GC 지표가 모두 평소 수준이다. 대신 synchronized 잠금 대기 스레드가 평소 0에서 최대 18로 올랐고, RunningBadgeCache의 sleep(4000) 잠금이 원인으로 보인다.
