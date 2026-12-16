# 장애 z
실제 원인: 완료할 때마다 isLongestRun이 사용자의 전체 완료 기록을 읽고 기록마다 경로를 지연 로딩하는 N+1/전체 적재. 해결은 max(distance) 집계와 exists 조건.

### G012
[요약]
API 평균 응답 지연(평소 0.052초 → 최대 1.118초), 5xx·에러 로그는 없음
[원인 후보]
완료 처리 중 isLongestRun 람다에서 머무는 스레드가 덤프 2회 관찰됨. 사용자의 완료 기록 전체를 읽고 비교하는 부분이 CPU를 쓰는 것으로 보임
요청 수는 평소 수준인데 앱 CPU·힙·GC 시간이 14:07:37~52부터 올라 요청당 처리 비용이 커진 것으로 보임. 코드와의 직접 연결은 미확인
열린 트랜잭션 1개(2초)는 있었으나 잠금 대기는 0개이고 DB 연결도 최대 2개라 DB 잠금이 주원인일 가능성은 낮아 보임
[가설 검증]
[미확정] 완료 요청의 isLongestRun이 사용자의 완료 기록 전부를 메모리에 올려 경로를 필터링해, 힙과 GC와 CPU가 함께 올랐다.
  isLongestRun이 완료 기록 전부를 읽는 코드는 확인되지만, 완료 기록 수와 routes 로딩량, 호출 빈도를 확인할 근거가 없다. 덤프 최상단 프레임도 코드와 맞지 않는다.
[미확정] 비동기 이벤트로 도는 CrewStatOutboxProcessor가 crew_stat_update_outbox를 처리하며 DB 연결과 긴 트랜잭션, CPU를 점유해 응답을 늦췄다.
  알림 직후 스레드 덤프의 뜨거운 스레드는 complete 요청 경로(isLongestRun)였고 outbox 스레드는 없다. 로그의 outbox 처리는 평소와 같은 간격이라 부하 증가가 보이지 않는다. 그러나 원인으로 확정할 근거가 부족하다.
[반박] 14일에 추가된 TraceIdFilter(Sentry 태그 설정)가 요청마다 오버헤드를 더해 CPU와 응답 시간을 올렸을 가능성이 있다.
  반박 조건 충족: 필터가 있는 상태(14일 이후)의 평소 구간은 정상이고 지연은 14:07:37부터 시작. 덤프의 TraceIdFilter는 37행(chain.doFilter)에 있어 필터 내부 대기가 아님.

### G064
[요약]
완료 기록 API(RunningController.complete) 응답이 느려짐. 5xx와 에러 로그는 없음
[원인 후보]
completeRunning → isLongestRun이 사용자의 완료 기록 전체를 읽고 필터링하는 CPU 작업. 덤프 3회 중 이 프레임이 반복 관찰됐고 CPU 상승 시점과 겹침. 기록 수는 로그에 없어 미확인
힙 사용과 GC 정지 비율이 14:03:48~14:04:03 사이 함께 올라감. 위 작업의 메모리 할당이 원인일 수 있으나 확인되지 않음
DB 잠금 대기는 관찰되지 않아 잠금 경합 가능성은 낮음. 연결 수 상승의 원인은 로그로 확인되지 않음
[가설 검증]
[미확정] 완료 기록 때 isLongestRun이 사용자의 모든 완료 기록과 경로를 메모리에 올려 비교해, 기록이 많은 사용자에게서 CPU·힙·GC가 급증한다.
  코드상 isLongestRun은 완료 기록 전체와 경로를 불러오고, 스레드 덤프에도 이 람다가 보인다. 다만 사용자별 기록 수와 경로 수는 증거에 없고, 기록이 많은 사용자 특정도 안 됐다.
[미확정] 최근 RunningServiceImpl 변경으로 완료 처리 경로의 조회 방식이 바뀌어, 14:03:48 이후 완료 요청마다 무거운 연산이 추가되었다.
  isLongestRun이 완료 경로에 추가된 것은 확인되나, 그 변경은 2026-12-14 커밋이라 14:03:48 직전 변경이라는 세부와 맞지 않는다. 배포 시점과 실행 버전도 확인되지 않았다.
[반박] 같은 JVM에서 돌아가는 비동기 작업(CrewStatOutboxProcessor 등)이 완료 이벤트 뒤에 밀린 outbox를 한꺼번에 처리하며 CPU, 힙, DB 연결을 쓰고 있다.
  반박 조건에 해당한다. 알림 직후 스레드 덤프 샘플 전부가 요청 스레드(RunningController.complete, isLongestRun)에만 있고 CrewStatOutboxProcessor 등 비동기 처리 프레임은 없다.

### G070
[요약]
러닝 완료 요청의 isLongestRun 구간에서 CPU·힙이 올라 API 응답이 느려짐
[원인 후보]
completeRunning → isLongestRun이 사용자의 완료 기록을 모두 조회해 순회하는 구간(RunningServiceImpl:294~296)에서 스레드가 반복 관찰됨. 기록 수와 경로 지연로딩 여부는 로그에 없어 미확인.
힙 사용 비율이 평소 0.226에서 최대 0.689로, GC 정지 비율이 최대 0.101로 올라감. 대량 객체 생성에 따른 메모리·GC 부담이 함께 있었을 가능성. 원인으로 단정할 수 없음.
DB는 열린 트랜잭션 1개(2초), 연결 최대 2, 잠금 대기 0이라 DB 잠금이 주원인일 근거는 약함.
[가설 검증]
[미확정] 러닝 완료 시 isLongestRun이 사용자의 완료 기록 전체를 읽고 각 기록의 routes를 지연 로딩해 요청마다 쿼리와 CPU가 커진다. 기록이 쌓일수록 느려진다.
  isLongestRun은 완료 기록 전체를 읽고 각 기록의 routes에 접근하지만, routes의 로딩 방식(지연 로딩 여부)과 기록 수에 따른 쿼리 수·지연 증가는 아직 확인되지 않았다. 반박 조건도 확인되지 않았다.
[미확정] 완료 기록 전체와 routes를 메모리에 올리면서 힙이 0.689까지 차고 GC 정지가 늘어 응답이 느려졌다.
  코드상 isLongestRun이 완료 기록 전체를 읽고 routes.size()로 지연 로딩을 건드리며, 힙과 GC도 같은 시점에 올랐다. 하지만 힙 덤프나 GC 로그가 없어 힙 증가의 원인이 이 경로인지 확인되지 않는다. 반박 조건(힙·GC 정상화)도 보이지 않는다.
[미확정] 최근 배포된 TraceIdFilter(2026-12-14 커밋)가 요청마다 Sentry 태그를 설정해 부하를 늘렸을 가능성이 있다.
  TraceIdFilter는 모든 요청 스택에 통과 지점으로만 보이고 핫스팟이 아니다. 요청 수는 평소 수준이다. 배포 시각과 TraceIdFilter가 그 빌드에 있었는지는 확인되지 않는다.

### G073
[요약]
완료 기록 API(complete) 응답이 느려짐. CPU·GC 부하가 올랐고 5xx와 에러 로그는 없음
[원인 후보]
completeRunning→isLongestRun 순회(RunningServiceImpl:294)에서 RUNNABLE이 반복 관찰되고 CPU 상승 시점과 맞음. 기록 규모는 로그에 없어 미확인
힙 최대 68.9%, GC 중단 최대 10.1%로 GC 부담이 함께 올랐음. 객체 증가의 원인이 위 순회인지는 확인되지 않음
열린 트랜잭션 2초, DB 연결 최대 2개. 잠금 대기는 관찰되지 않아 DB 잠금이 주원인일 가능성은 낮아 보임
[가설 검증]
[미확정] 완료 처리의 isLongestRun이 사용자의 완료 기록 전체를 읽고 routes를 지연 로딩해 힙과 CPU를 키우고, GC와 긴 트랜잭션으로 응답을 늦춘다.
  요청 스레드가 completeRunning/isLongestRun(294행 routes 접근)에 머문 샘플과 DB 열린 트랜잭션 2초가 가설과 맞다. 하지만 기록 수와 routes의 지연 로딩 여부는 확인되지 않아 판정할 수 없다.
[미확정] 완료 후 비동기 크루 통계 outbox 처리(CrewStatOutboxProcessor)가 같은 시점에 DB 연결과 트랜잭션을 잡고 있어 응답이 느려진다.
  반박 조건은 해당하지 않는다. outbox 처리 로그가 14:06 구간에 있다. 하지만 알림 시점 덤프에는 outbox 스레드가 없고, 덤프의 요청 스레드는 isLongestRun에서 CPU를 쓴다. 가설을 직접 확인할 증거가 부족하다.

### G088
[요약]
API 응답 지연: 평균 응답 0.05초→최대 1.1초, 14:11:39부터 상승. 러닝 완료 요청에서 CPU 점유 관측
[원인 후보]
RunningServiceImpl.isLongestRun(294행): 사용자의 완료 기록 전체를 읽어 경로 수 필터 후 최대 거리를 계산. 덤프 3회 중 여러 번 이 구간에서 RUNNABLE로 관측됨 (기록·경로 수는 미확인)
힙 사용 최대 0.689, GC 정지 최대 10%(14:11:54부터)로 메모리 할당 부담이 커짐. 위 연산의 할당량과의 연관은 아직 확인되지 않음
요청 수는 평소 수준이고 DB 잠금 대기·외부 호출 실패는 관측되지 않음. 트래픽 증가보다 요청당 처리 비용 증가와 맞는 양상
[가설 검증]
[미확정] completeRunning의 isLongestRun이 사용자의 완료 기록 전체를 읽고 각 기록의 routes를 지연 로딩해 N+1 쿼리와 메모리 증가를 만든다.
  isLongestRun이 완료 기록의 routes를 순회하는 지연 로딩 경로는 코드와 스레드 덤프에서 확인된다. 그러나 사용자별 완료 기록 수와 실제 발생한 쿼리 수가 없어 N+1과 메모리 증가의 크기를 판단할 수 없다.
[미확정] 기록이 누적될수록 매 완료 요청이 전체 기록을 메모리에 올려 힙 사용률(최대 0.689)과 GC 정지(최대 0.101)가 함께 오른다.
  완료 시 전체 기록을 올리는 경로(isLongestRun)와 스레드 샘플은 맞지만, 사용자별 완료 기록 수와 완료 요청 시각이 없어 누적 원인을 확정할 수 없다. 힙 상승이 14:11:39에 갑자기 시작한 점도 확인이 필요하다.
[미확정] 앱 CPU(최대 0.713)와 서버 전체 CPU(최대 0.864)의 차이만큼 앱 밖 프로세스가 CPU를 쓰고 있어 장애 원인의 일부일 수 있다.
  앱 최대 0.713, 서버 전체 최대 0.864의 차이는 앱 밖 CPU 사용을 보여주지만 원인 기여는 못 정함. 서버 점검 결과와 CPU 로그 조회가 비어 있어 반박 근거도 없음.

### G089
[요약]
14:15 API 응답 지연. 러닝 완료(complete) 경로에서 CPU·힙 사용과 GC 시간이 평소보다 크게 올라 있음
[원인 후보]
스레드 덤프 여러 번에서 completeRunning → isLongestRun(294·296행)이 RUNNABLE로 관찰됨. 완료 기록 전체를 읽어 경로 수를 검사하는 로직이 부하일 가능성 (기록 수는 미확인)
힙 사용률 최대 0.689, GC 정지 비율 최대 0.101로 함께 상승. 메모리 부담이 GC 지연으로 이어졌을 가능성 (단정 아님)
열린 트랜잭션 1개(2초째)는 있었으나 잠금 대기는 조회 시점과 평소 관찰 구간 모두 없음. DB 잠금이 주원인일 가능성은 낮음, 해당 트랜잭션 내용은 미확인
[가설 검증]
[추정] completeRunning이 트랜잭션을 연 채로 isLongestRun 계산을 하여 DB 연결과 열린 트랜잭션(2초)을 오래 붙잡고 있다.
  RunningServiceImpl 클래스 전체에 @Transactional이 있어 completeRunning 전체가 트랜잭션 안에서 돈다. isLongestRun은 그 안(224행)에서 호출되고 스레드 덤프에도 completeRunning→isLongestRun 중 RUNNABLE이 찍혔다. 반박 조건에 해당하지 않는다. 2초 트랜잭션이 이 경로의 것인지…
  근거: src/main/java/com/waytoearth/service/running/RunningServiceImpl.java:44 `@Transactional`
  근거: src/main/java/com/waytoearth/service/running/RunningServiceImpl.java:224 `if (savedRecord.getTitle() == null && isLongestRun(authUser.getUserId(), distanceKm)) {`
  근거: 스레드 덤프 `at com.waytoearth.service.running.RunningServiceImpl.isLongestRun(RunningServiceImpl.java:296)`
[미확정] completeRunning의 isLongestRun이 사용자의 완료 기록 전체를 읽고 각 기록의 routes를 지연 로딩해 같은 요청 안에서 쿼리와 CPU 작업이 폭증한다.
  N+1 경로는 코드상 성립한다(EntityGraph·fetch join 없음, routes 지연 로딩). 하지만 실행 중 쿼리 수 지표가 없고, 스레드 덤프 3회 중 1회만 294행에서 보였으며 스택에 Hibernate 프레임이 없어 원인이라는 직접 증거는 부족하다.
[미확정] 완료 기록 전체와 routes를 한 요청에서 메모리에 올리면서 힙이 0.226에서 0.689로 차고 GC가 멈춘 시간이 늘어난 것이다.
  completeRunning의 isLongestRun이 완료 기록 전부의 routes를 읽는 것은 코드로 확인된다. 그러나 힙이 요청 후 내려갔는지, GC 멈춤이 이 요청과 맞물리는지는 최대값 지표로만 보여서 판정할 수 없다.

### G099
[요약]
알림 직후 API 응답이 느려짐(평균 최대 1.118초, 평소 0.052초). 5xx와 에러 로그는 없음.
[원인 후보]
completeRunning → isLongestRun(294행)이 사용자의 완료 기록 전체를 읽고 메모리에서 계산하는 경로가 스레드 덤프 RUNNABLE 스택에 반복 등장. 기록 수와 routes 로딩 방식은 미확인.
앱 CPU(최대 0.713), 힙(최대 0.689), GC 정지(최대 10.1%)가 14:10:13~28부터 함께 올라, 같은 경로의 메모리 부담이 지연을 키웠을 가능성. 인과는 미확인.
DB 잠금은 근거가 약함: 알림 직후 잠금 대기 0개, 열린 트랜잭션 1개(2초). 이 긴 트랜잭션이 완료 요청인지는 확인 필요.
[가설 검증]
[추정] completeRunning이 한 트랜잭션 안에서 isLongestRun 계산을 하므로, 계산이 끝날 때까지 DB 연결 하나를 2초 넘게 쥐고 있어 응답이 느려진다.
  completeRunning은 클래스 수준 @Transactional 안에서 isLongestRun을 호출하고, 알림 때 열린 트랜잭션 2초와 스레드가 isLongestRun에 머문 모습이 관찰됨. 다만 2초 전부가 이 계산 때문인지는 샘플로 확정되지 않음.
  근거: src/main/java/com/waytoearth/service/running/RunningServiceImpl.java:44 `@Transactional`
  근거: src/main/java/com/waytoearth/service/running/RunningServiceImpl.java:224 `if (savedRecord.getTitle() == null && isLongestRun(authUser.getUserId(), distanceKm)) {`
  근거: DB 상태 `열린 트랜잭션 1개(가장 오래된 것 2초째), 잠금을 기다리는 트랜잭션 0개`
[미확정] isLongestRun이 사용자의 완료 기록 전체를 읽고 각 기록의 routes를 지연 로딩해, 한 요청에서 쿼리와 객체가 기록 수만큼 늘어나 CPU를 쓴다.
  CPU 상승과 isLongestRun 필터 줄(294)의 관찰은 가설과 맞지만, 완료 기록 수와 실제 쿼리 수를 본 증거가 없다. routes 매핑의 fetch 방식도 확인하지 못했다.
[미확정] 완료 기록과 경로 점 목록이 요청 중 힙에 한꺼번에 올라가서 힙 사용률이 0.689까지 오르고 GC가 멈춘 시간 비율이 0.101까지 올라갔다.
  힙과 GC 상승은 관찰됐지만 재확인 지표는 창 최대값뿐이라 알림 후 힙이 내려갔는지 알 수 없다. 기록 전체 로드가 힙을 올렸다는 연결도 확인되지 않았다.

### G125
[요약]
14:15:38경부터 러닝 완료 API(RunningController.complete) 응답이 느려지고 앱 CPU·힙이 함께 상승
[원인 후보]
completeRunning의 isLongestRun이 완료 기록을 전부 조회한 뒤 기록마다 getRoutes()를 호출(294행). 스레드 샘플 대부분이 이 경로에서 RUNNABLE
같은 경로에서 힙 사용 최대 0.689, GC 멈춤 최대 0.101, IdentityHashMap.resize 관측. 기록 수에 따른 메모리 부담이 원인일 가능성이 있으나 확인 필요
열린 트랜잭션 1개(2초째)가 있었지만 잠금 대기는 없어 DB 잠금이 원인이라는 근거는 약함
[가설 검증]
[미확정] 완료 요청마다 사용자의 완료 기록 전체를 읽고 각 기록의 routes를 지연 로딩해 N+1이 발생하며, 이것이 앱 CPU와 응답 시간 상승의 원인이다.
  코드상 N+1 구조는 맞다(fetch join·EntityGraph 없음, routes는 지연 로딩). 그러나 요청당 SQL 수를 본 증거가 없고, 스레드 덤프의 핫 프레임에 Hibernate/JDBC가 없어 원인 여부를 확정할 수 없다.
[미확정] 사용자의 완료 기록 수가 많아 isLongestRun이 메모리에 큰 목록을 올리고, 그 할당이 GC 시간과 힙 사용률 상승을 함께 일으켰다.
  isLongestRun이 전체 완료 기록과 경로를 메모리에 올리는 것은 코드와 스레드 덤프로 뒷받침되지만, 사용자의 완료 기록 수가 많았다는 근거가 없다. 재확인 지표도 최근 구간 최대값이라 회복 여부를 보여주지 않는다.
[미확정] 최근 배포 이후 isLongestRun 비교 로직이 추가되거나 바뀌어 완료 요청 비용이 늘었다.
  isLongestRun은 2026-12-14 커밋 ddf4887로 추가되어 기각 조건에 해당하지 않는다. 다만 배포 시점과 이 경로가 지연을 만든다는 증거가 부족해 확정할 수 없다.

### G135
[요약]
완료 기록 API 응답 지연. 완료 처리 중 최장 기록 비교 구간에서 CPU·힙 사용이 함께 오름
[원인 후보]
RunningServiceImpl.isLongestRun(294~296행): 완료 기록을 읽어 메모리에서 최댓값을 구함. 덤프 샘플 5개 중 4개가 complete 경로, 2개가 이 람다 안에서 관찰됨 (기록 수는 미확인)
힙 사용 최대 0.689, GC 멈춤 최대 10.1%로 14:09:08부터 상승. 원인이 위 조회 때문인지는 확인되지 않음
열린 트랜잭션 1개(2초), 잠금 대기 0개. 잠금 경합의 근거는 약하고, 긴 트랜잭션이 완료 처리와 관련 있는지는 미확인
[가설 검증]
[미확정] completeRunning의 isLongestRun이 사용자의 완료 기록 전체를 읽고 각 기록의 routes를 지연 로딩해 힙과 CPU를 키우고 GC를 늘린다.
  isLongestRun이 routes를 지연 로딩하는 것은 코드상 맞다. 하지만 기록 수와 routes 크기를 모르고, 힙 상승이 이 호출 때문이라는 증거도 없어 판정할 수 없다.
[미확정] completeRunning이 트랜잭션을 열어 둔 채 메모리 계산(isLongestRun, 경로 변환)을 해서 DB 연결과 열린 트랜잭션이 2초 이상 유지되고, 그 사이 요청이 적체된다.
  CPU를 쓰는 isLongestRun 호출은 스레드 덤프로 보이지만, 열린 트랜잭션의 경계와 주인을 확인할 증거가 없다. 반박 조건도 확인되지 않았다.
[미확정] 완료 요청마다 트리거되는 크루 통계 아웃박스 처리(CrewStatOutboxProcessor)가 무거워 CPU와 DB 연결을 소모하고 API 응답을 느리게 한다.
  3회 스레드 덤프에 아웃박스 프레임이 없고, 요청 스레드의 isLongestRun이 대신 잡혔다. 다만 아웃박스 적체와 부하는 확인되지 않아 판정할 수 없다.

### G136
[요약]
러닝 완료 API(RunningController.complete) 응답이 14:05부터 느려지고 CPU·힙·GC가 함께 올라감
[원인 후보]
완료 경로의 isLongestRun(RunningServiceImpl 294행)이 스레드 덤프에서 반복 관찰됨. 힙·CPU 상승 시점과 맞아 이 부분의 부하가 유력. 기록 수·경로 크기는 로그에 없어 미확인
힙 사용 최대 0.689, GC 정지 비율 최대 0.101로 메모리 압박에 따른 GC 지연이 응답 지연의 일부일 가능성
DB 쪽 가능성은 낮음: 조회 시점 잠금 대기 0, 연결 최대 2, 5xx 없음. 열린 트랜잭션 2초가 완료 경로인지는 확인 안 됨
[가설 검증]
[미확정] completeRunning의 isLongestRun이 사용자의 완료 기록 전체와 GPS 경로를 메모리에 올려 CPU·힙·GC 사용을 키운다.
  isLongestRun이 기록 전체와 경로를 읽는 것은 코드로 확인되지만, 사용자별 기록 수와 힙·GC 증가의 원인이 이 메서드라는 증거가 없다. 반박 조건도 확인되지 않았다.
[미확정] completeRunning 트랜잭션 안에서 isLongestRun이 실행되어 트랜잭션과 DB 연결을 CPU 작업 동안 오래 붙잡는다.
  completeRunning 메서드에는 @Transactional이 없고 @CacheEvict만 있다. 클래스 수준 트랜잭션 경계와 호출자(JourneyServiceImpl) 쪽 경계는 확인되지 않아 반박도 지지도 할 수 없다.
[반박] 2026-12-14 추가된 TraceIdFilter와 관측 설정(Sentry 태그, tracer)이 요청마다 부하를 주어 응답 지연의 원인이 된다.
  스레드 덤프의 실제 작업 위치는 RunningServiceImpl.isLongestRun 람다와 RunningController.complete다. TraceIdFilter 줄 37은 chain.doFilter 호출 통과 지점일 뿐이라 가설과 어긋난다.
