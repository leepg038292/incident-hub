# 장애 y
실제 원인: 주간 통계의 @Cacheable(value="userSummary", key="#user.userId")가 UserService.getSummary와 같은 캐시 이름과 키를 써서 값이 섞여 ClassCastException. 해결은 캐시 이름 분리.

### G015
[요약]
/me/summary 요청에서 응답 DTO 간 ClassCastException이 발생해 500 오류가 남
[원인 후보]
같은 캐시 키에 두 응답 타입이 섞여 저장·반환되는 것으로 보임. 두 방향 ClassCastException이 같은 구간에 14건·12건 교차로 발생. 캐시 설정은 로그에 없어 미확인
UserController 최근 커밋(26d59b4)의 Vary 헤더 추가는 HTTP 응답 헤더 변경이라, 서비스 내부 타입 캐스팅과 직접 연결하는 로그 근거는 없음
[가설 검증]
[추정] getSummary와 주간 통계 조회가 같은 캐시 이름과 키(userId)를 공유해 서로 다른 DTO를 저장하고 읽어서 양방향 ClassCastException이 난다.
  두 메서드가 같은 캐시 이름 "userSummary"와 같은 userId 키를 쓴다. 양방향 ClassCastException 로그도 이 가설과 맞는다. 캐시 설정 파일은 없어 확인하지 못했다.
  근거: src/main/java/com/waytoearth/service/user/UserService.java:188 `@Cacheable(value = "userSummary", key = "#userId")`
  근거: src/main/java/com/waytoearth/service/statistics/StatisticsServiceImpl.java:29 `@Cacheable(value = "userSummary", key = "#user.userId")`
  근거: 로그 `java.lang.ClassCastException: class com.waytoearth.dto.response.user.UserSummaryResponse cannot be c…`
[미확정] 최근 커밋이 통계 서비스의 반환 타입이나 캐시 저장 방식을 바꿔, 주간 통계 값이 사용자 요약 키에 잘못 들어가고 있다.
  인용한 근거를 확인하지 못함
[반박] Vary와 Cache-Control 헤더(commit 26d59b4, 160a639)가 HTTP 응답 캐시를 잘못 섞어 다른 DTO를 돌려준다.
  예외는 서버 내부 UserService 프록시의 getSummary에서 DTO 캐스팅 중 발생했다. HTTP 헤더는 응답이 나간 뒤 클라이언트·프록시 쪽 캐시만 바꾸므로 서버가 이 ClassCastException을 낼 수 없다.

### G027
[요약]
내 요약 조회(/me/summary)가 응답 타입 캐스팅 오류(ClassCastException)로 500 서버 오류가 남.
[원인 후보]
UserSummaryResponse 자리에 RunningWeeklyStatsResponse가 들어옴. 두 타입이 서로 바뀌는 방향으로 13:58:03과 13:58:07에 각각 에러가 반복되어, 같은 저장소나 캐시에 타입이 섞였을 가능성이 있음. 캐시 코드는 확인 안 됨.
로그에 나온 최근 커밋(26d59b4, 160a639)은 Cache-Control과 Vary 헤더만 추가해 반환 타입을 바꾸지 않음. 직접 원인으로 보기 어렵고 배포 시점과의 관계는 확인 안 됨.
UserService.getSummary 내부에서 다른 서비스의 결과를 잘못 반환하는 매핑 오류 가능성. 스택은 getSummary 프록시에서 끝나 내부 코드는 확인 안 됨.
[가설 검증]
[추정] getSummary와 주간 통계 메서드가 같은 캐시 이름이나 키(userId)를 공유해, 한쪽이 저장한 객체를 다른 쪽이 꺼내 캐스팅에 실패한다.
  두 메서드가 같은 캐시 이름 "userSummary"와 같은 userId 키를 쓴다. 반박 조건인 이름·키 분리나 타입별 저장소 분리는 증거에 없다. 양방향 캐스팅 오류도 공유 캐시와 맞는다.
  근거: src/main/java/com/waytoearth/service/statistics/StatisticsServiceImpl.java:29 `@Cacheable(value = "userSummary", key = "#user.userId")`
  근거: src/main/java/com/waytoearth/service/user/UserService.java:188 `@Cacheable(value = "userSummary", key = "#userId")`
  근거: 로그 `java.lang.ClassCastException: class com.waytoearth.dto.response.statistics.RunningWeeklyStatsRespons…`
[반박] 앱 인스턴스나 배포 버전이 서로 다르고 같은 외부 캐시 키 공간을 공유해, 다른 타입의 값이 섞여 들어온다. 설정 내용은 확인 불가.
  가설의 전제인 '외부 캐시 공유'와 어긋난다. 캐시 매니저는 Caffeine(JVM 안 로컬 캐시)이라 여러 인스턴스나 버전이 같은 키 공간을 공유할 수 없다. 에러도 한 프로세스 안에서 난다.

### G038
[요약]
내 요약 조회(/me/summary)가 응답 타입 캐스팅 오류(ClassCastException)로 실패, 13:52부터 에러 증가
[원인 후보]
UserService.getSummary가 다른 응답 타입(RunningWeeklyStatsResponse)을 받음. 두 방향 캐스트 오류가 모두 보여 공유 캐시나 키 충돌이 의심되나 UserService 코드는 확인 못 함
최근 커밋(26d59b4, 160a639)은 Cache-Control/Vary 헤더만 추가해 이 예외와의 직접 연관 근거가 로그에 없음. 서비스 계층 확인 필요
[가설 검증]
[추정] getSummary와 주간 통계가 같은 캐시 이름·키를 공유해, 한쪽이 저장한 DTO를 다른 쪽이 꺼내 캐스팅에 실패한다.
  getSummary(UserService)와 getWeeklyStats(StatisticsServiceImpl) 모두 캐시 이름 "userSummary"와 userId 키를 쓴다. 저장 공간이 겹치므로 반박 조건에 해당하지 않는다.
  근거: src/main/java/com/waytoearth/service/user/UserService.java:188 `@Cacheable(value = "userSummary", key = "#userId")`
  근거: src/main/java/com/waytoearth/service/statistics/StatisticsServiceImpl.java:29 `@Cacheable(value = "userSummary", key = "#user.userId")`
  근거: 로그 `12건, 처음 13:52:53.746: ERROR c.w.exception.GlobalExceptionHandler : 예상치 못한 서버 오류 | java.lang.ClassCas…`
[미확정] 주간 통계 DTO를 사용자 요약 키에 넣는 수동 캐시 쓰기가 있어, 키 문자열 충돌로 두 DTO가 뒤섞인다.
  핵심은 맞다: 두 메서드가 같은 "userSummary" 캐시에 userId 키를 쓴다. 다만 가설의 "수동 캐시 쓰기"는 어긋난다. 실제로는 선언형 @Cacheable이다.
[반박] 캐시가 아니라 제네릭 또는 unchecked 캐스트가 있는 공용 헬퍼가 잘못된 타입을 반환하는 직접 원인일 수 있다.
  가설은 캐시가 아니라 공용 헬퍼의 타입 오류라고 보지만, 같은 "userSummary" 캐시를 두 메서드가 같은 키 값으로 쓰고 있어 캐시 충돌이 직접 원인이다. unchecked 캐스트는 찾지 못했다.

### G048
[요약]
내 요약 조회(/users/me/summary)에서 응답 타입 불일치로 ClassCastException, 500 발생
[원인 후보]
UserService.getSummary가 UserSummaryResponse 대신 RunningWeeklyStatsResponse를 반환한 것으로 보임. 스택 최상단이 서비스 호출이고 컨트롤러 76행에서 캐스트가 실패함. 서비스 코드는 미확인.
같은 시점(13:58:50~54)에 두 방향 캐스트 오류가 모두 발생해, 두 응답이 같은 캐시 이름이나 키를 공유할 가능성. 캐시 설정은 로그에 없어 미확인.
[가설 검증]
[추정] UserService.getSummary와 통계 쪽이 같은 캐시 이름이나 같은 userId 키를 공유해 서로 다른 응답 타입이 섞여 읽힌다.
  getSummary와 통계 getWeeklyStats가 같은 캐시 이름 "userSummary"와 같은 userId 키를 쓴다. 두 방향의 ClassCastException이 모두 로그에 있어 캐시 공유와 맞는다. 반박 조건(DB 결과 타입 오류)은 보이지 않는다.
  근거: src/main/java/com/waytoearth/service/statistics/StatisticsServiceImpl.java:29 `@Cacheable(value = "userSummary", key = "#user.userId")`
  근거: src/main/java/com/waytoearth/service/user/UserService.java:188 `@Cacheable(value = "userSummary", key = "#userId")`
  근거: 로그 `java.lang.ClassCastException: class com.waytoearth.dto.response.user.UserSummaryResponse cannot be c…`
[미확정] 수동 캐시 키 문자열(예: user:summary:{id})을 통계 쪽이 같은 형식으로 저장해, 이 키를 읽는 쪽이 다른 타입을 역직렬화한다.
  핵심 원인은 맞다. 통계와 요약이 같은 캐시 "userSummary"의 같은 키(userId)를 쓴다. 다만 "수동 캐시 키 문자열 user:summary:{id}"는 틀려서, 실제로는 @Cacheable이 만든 키다. 반박 조건(키가 전혀 안 겹침)에는 해당하지 않는다.
[반박] 커밋 26d59b4·160a639의 캐시 헤더 변경 자체가 원인이라기보다, 서버 측 캐시 계층이 이 변경과 같은 시점에 바뀌었을 가능성이 있다(확인 불가).
  커밋 26d59b4 diff는 Vary 헤더 추가와 주석만 바꾸고 캐시 저장이나 키 변경이 없다. 반박 조건에 해당하고, ClassCastException은 응답 헤더 이전 서비스 계층에서 난다.

### G050
[요약]
UserService.getSummary가 요약 대신 주간 러닝 통계 응답을 반환해 ClassCastException 발생, 요약 조회 실패.
[원인 후보]
두 응답 타입이 서로 뒤바뀌어 실패(양방향 ClassCastException)해, 같은 캐시 이름이나 키를 공유할 가능성이 큼. 캐시 설정 코드는 로그에 없어 미확인.
서비스 계층 변경으로 반환 타입이 바뀌었을 가능성. UserService 변경 이력은 로그에 없어 미확인. 최근 커밋은 컨트롤러 헤더만 바꿔 직접 원인 근거는 약함.
[가설 검증]
[추정] UserService.getSummary의 @Cacheable(또는 같은 캐시 이름·키)를 주간 통계 메서드도 써서, 같은 userId 키에 서로 다른 응답 타입이 들어가 두 요청이 번갈아 ClassCastException을 낸다.
  getSummary와 StatisticsServiceImpl 29행이 같은 캐시 "userSummary"에 userId 키를 쓴다. 로그에 두 타입이 양방향으로 캐스팅 실패해 번갈아 오류가 난다. 29행 메서드가 주간 통계 메서드인지는 확인하지 못했다.
  근거: src/main/java/com/waytoearth/service/user/UserService.java:188 `@Cacheable(value = "userSummary", key = "#userId")`
  근거: src/main/java/com/waytoearth/service/statistics/StatisticsServiceImpl.java:29 `@Cacheable(value = "userSummary", key = "#user.userId")`
  근거: 로그 `12건, 처음 13:53:59.746: ERROR c.w.exception.GlobalExceptionHandler : 예상치 못한 서버 오류 | java.lang.ClassCas…`
[미확정] Redis 등 공유 캐시 저장소에 다른 타입(RunningWeeklyStatsResponse)으로 쓰인 항목이 summary 키로 남아 있어, 배포 전후 키 형식이나 타입이 바뀐 뒤 역직렬화 시 캐스트가 실패한다.
  핵심은 맞다: 같은 userSummary 캐시에 userId 키로 두 타입이 써져 캐스트가 실패한다. 다만 '공유 Redis'와 '배포 전후'는 코드와 어긋난다. 캐시는 로컬 Caffeine이고 원인은 680155a 커밋이다.

### G057
[요약]
/users/me/summary 조회 시 UserService.getSummary에서 ClassCastException으로 500 오류 발생 (13:55:52부터 반복)
[원인 후보]
두 응답 타입(UserSummaryResponse↔RunningWeeklyStatsResponse)이 서로 뒤바뀌는 양방향 캐스팅 오류가 찍힘. 같은 캐시나 키를 공유해 다른 타입 객체가 반환된 것으로 보임. 캐시 코드는 확인 안 됨
예외는 getSummary 내부에서 발생하고 캐시 헤더 설정 전 단계라, 최근 커밋 160a639·26d59b4의 캐시 헤더 변경이 직접 원인일 가능성은 낮아 보임
서비스에서 두 응답 타입을 같은 경로로 반환·변환하는 코드 문제 가능성. 로그만으로는 확인 불가, 소스 확인 필요
[가설 검증]
[추정] UserService.getSummary와 러닝 주간 통계 메서드가 같은 캐시 이름과 userId 키를 공유해, 서로의 응답 객체를 읽고 ClassCastException이 양방향으로 난다.
  두 메서드가 같은 캐시 이름 "userSummary"와 userId 키를 쓰고, getSummary도 @Cacheable을 쓴다. 로그에 양방향 ClassCastException이 모두 찍혀 가설의 핵심과 맞는다.
  근거: src/main/java/com/waytoearth/service/user/UserService.java:188 `@Cacheable(value = "userSummary", key = "#userId")`
  근거: src/main/java/com/waytoearth/service/statistics/StatisticsServiceImpl.java:29 `@Cacheable(value = "userSummary", key = "#user.userId")`
  근거: 로그 `12건, 처음 13:55:56.746: ERROR c.w.exception.GlobalExceptionHandler : 예상치 못한 서버 오류 | java.lang.ClassCas…`
[미확정] 최근 UserService 쪽 캐시 설정 변경(키 생성 또는 캐시 이름)이 배포되면서, 기존 캐시 항목과 새 항목의 타입이 섞여 읽힌다.
  핵심 원인은 맞다. 같은 "userSummary" 캐시와 userId 키를 getSummary와 getWeeklyStats가 공유해 타입이 섞인다. 다만 캐시 변경은 UserService가 아니라 StatisticsServiceImpl 680155a 커밋에서 생겼다. 배포 시점도 Deploy 로그가 없어 확인되지 않았다.

### G067
[요약]
내 요약 조회(/me/summary)에서 UserSummaryResponse와 RunningWeeklyStatsResponse 간 타입 캐스팅이 실패함 (13:55부터, 약 26건)
[원인 후보]
같은 캐시 키를 요약 조회와 주간 통계 조회가 공유했을 가능성. 두 방향 캐스트 오류가 번갈아 발생하고 SpringCGLIB 프록시를 거침. 캐시 설정 코드는 미확인
UserService 내부에서 두 응답 타입이 섞이는 코드 경로가 있을 가능성. 서비스 코드가 로그에 없어 확인 불가. 13:55 이전 변경 여부도 미확인
[가설 검증]
[추정] UserService.getSummary가 @Cacheable 프록시(SpringCGLIB)로 감싸여 있고, 통계 쪽 주간 메서드와 같은 캐시 이름·키(userId)를 공유해 서로 다른 응답 타입이 섞여 저장·조회되는 캐시 키 충돌이다.
  getSummary(UserService.java:188)와 getWeeklyStats(StatisticsServiceImpl.java:29)가 같은 "userSummary" 캐시 이름과 userId 키를 쓴다. 반대 방향 ClassCastException도 캐시 공유와 맞는다.
  근거: src/main/java/com/waytoearth/service/statistics/StatisticsServiceImpl.java:29 `@Cacheable(value = "userSummary", key = "#user.userId")`
  근거: src/main/java/com/waytoearth/service/user/UserService.java:188 `@Cacheable(value = "userSummary", key = "#userId")`
  근거: 로그 `java.lang.ClassCastException: class com.waytoearth.dto.response.statistics.RunningWeeklyStatsRespons…`
[추정] 통계 쪽 주간 조회 메서드가 캐시에 RunningWeeklyStatsResponse를 저장하면서 getSummary와 같은 키를 쓰고, 두 방향 오류가 모두 그 캐시 항목을 역직렬화하며 발생한다.
  두 메서드가 같은 캐시 이름 "userSummary"와 같은 userId 키를 쓴다. 양방향 ClassCastException 로그와 맞는다. 캐시 저장소 종류는 확인하지 않았다.
  근거: src/main/java/com/waytoearth/service/statistics/StatisticsServiceImpl.java:29 `@Cacheable(value = "userSummary", key = "#user.userId")`
  근거: src/main/java/com/waytoearth/service/user/UserService.java:188 `@Cacheable(value = "userSummary", key = "#userId")`
  근거: 로그 `12건, 처음 13:55:05.746: ERROR c.w.exception.GlobalExceptionHandler : 예상치 못한 서버 오류 | java.lang.ClassCas…`

### G084
[요약]
GET /users/me/summary가 UserService.getSummary에서 타입 캐스팅 오류로 실패, 10분간 26건 발생
[원인 후보]
두 DTO 사이에서 반대 방향 캐스팅 오류가 모두 발생(14건, 12건). 같은 키를 공유하는 캐시 등에서 응답이 뒤섞였을 가능성이 있으나, 캐시 설정은 로그에 없어 미확인.
오류는 UserService 프록시(SpringCGLIB) 경로에서 발생. 최근 커밋(26d59b4, 160a639)은 HTTP Cache-Control/Vary 헤더만 바꿔 직접 원인이라 보기 어려움.
DB 잠금, DB 연결 대기, CPU, GC, 응답 시간은 평소 수준이라 자원 부족이 원인이라는 근거는 없음.
[가설 검증]
[추정] UserService.getSummary와 주간 통계 메서드가 같은 캐시 이름·키(userId)를 공유해, 한쪽이 저장한 객체를 다른 쪽이 읽어 ClassCastException이 난다.
  두 메서드가 같은 캐시 이름 "userSummary"와 같은 userId 키를 쓴다. 반박 조건(이름이나 키가 다름)에 해당하지 않고, 양방향 ClassCastException 로그와도 맞는다.
  근거: src/main/java/com/waytoearth/service/user/UserService.java:188 `@Cacheable(value = "userSummary", key = "#userId")`
  근거: src/main/java/com/waytoearth/service/statistics/StatisticsServiceImpl.java:29 `@Cacheable(value = "userSummary", key = "#user.userId")`
  근거: 로그 `12건, 처음 14:01:11.746: ERROR c.w.exception.GlobalExceptionHandler : 예상치 못한 서버 오류 | java.lang.ClassCas…`
[미확정] 최근 배포나 캐시 설정 변경으로 캐시 키 규칙이 바뀌어, 타입이 다른 값이 같은 키에 섞여 저장되기 시작했다.
  핵심 원인(같은 캐시 키에 다른 타입 값이 섞임)은 코드로 확인된다. 다만 "키 규칙이 바뀌었다"는 세부는 어긋난다. 키 규칙은 그대로이고 680155a가 같은 캐시 이름·키를 새로 쓰게 했다. 배포 시점도 확인되지 않았다.

### G113
[요약]
내 요약 조회(/users/me/summary)에서 응답 타입 ClassCastException이 반복 발생(앞뒤 10분 14건)
[원인 후보]
UserService.getSummary 호출이 CGLIB 프록시를 거치며 다른 타입의 값이 반환됨. 캐시 키 충돌이 의심되나 캐시 설정 코드는 로그에 없어 미확인.
같은 userId 키를 summary와 주간 통계(RunningWeeklyStatsResponse)가 공유할 가능성. 14:00:00 에러는 반대 방향 캐스트 오류로, 양방향 충돌 흔적임.
[가설 검증]
[추정] UserService.getSummary의 캐시(같은 이름이나 같은 userId 키)를 러닝 주간 통계 코드도 써서, 서로 다른 DTO가 같은 키에 저장되고 읽는 쪽이 다른 타입을 꺼내 ClassCastException이 난다.
  getSummary와 getWeeklyStats가 같은 캐시 이름 "userSummary"와 같은 userId 키를 쓴다. 두 메서드가 같은 항목을 읽고 쓰므로 서로 다른 DTO가 섞일 수 있다. 반박 조건에 해당하지 않는다.
  근거: src/main/java/com/waytoearth/service/user/UserService.java:188 `@Cacheable(value = "userSummary", key = "#userId")`
  근거: src/main/java/com/waytoearth/service/statistics/StatisticsServiceImpl.java:29 `@Cacheable(value = "userSummary", key = "#user.userId")`
  근거: 로그 `13:59:58.726 ERROR c.w.exception.GlobalExceptionHandler : 예상치 못한 서버 오류 | java.lang.ClassCastExceptio…`
[추정] 13:59:56부터 두 타입의 에러가 번갈아 나는 것은 같은 키를 두 인스턴스나 두 경로가 서로 다른 타입으로 덮어쓰기 때문일 수 있다. 26d59b4의 Vary 헤더는 응답 헤더일 뿐 서버 캐시와 무관해 원인으로 보기 어렵다.
  같은 캐시 이름 userSummary와 같은 키 userId를 두 경로가 서로 다른 타입으로 씀. 두 타입 에러가 13:59:56부터 같은 구간에 섞여 나와 반박 조건에 걸리지 않음. 인스턴스별 구분은 지표에 없어 확인 불가.
  근거: src/main/java/com/waytoearth/service/statistics/StatisticsServiceImpl.java:29 `@Cacheable(value = "userSummary", key = "#user.userId")`
  근거: src/main/java/com/waytoearth/service/user/UserService.java:188 `@Cacheable(value = "userSummary", key = "#userId")`
  근거: 로그 `13:59:58.726 ERROR c.w.exception.GlobalExceptionHandler : 예상치 못한 서버 오류 | java.lang.ClassCastExceptio…`
[미확정] 캐시 설정(CacheManager)의 값 직렬화 방식이 타입 정보를 저장하지 않거나 캐시 이름별로 분리하지 않아서, 어떤 키든 다른 클래스로 역직렬화되거나 잘못 캐스팅된다.
  핵심은 맞아 보인다. userSummary 캐시 하나에 UserSummaryResponse와 RunningWeeklyStatsResponse가 같이 들어가고 키도 같은 userId라 충돌한다. 다만 직렬화 원인은 어긋난다. Caffeine은 객체를 메모리에 그대로 두어 직렬화하지 않는다.

### G138
[요약]
GET /users/me/summary 요청에서 응답 DTO 타입 캐스팅 실패(ClassCastException)로 500 에러 발생
[원인 후보]
getSummary와 주간 러닝 통계 조회가 같은 캐시 키나 캐시 이름을 공유해 서로 다른 DTO가 섞여 반환된 것으로 추정. 두 방향 에러(14건, 12건)가 번갈아 나와 근거는 있으나 UserService 소스는 확인 안 됨.
캐시 직렬화 타입 정보와 실제 객체 타입이 어긋난 경우(예: 같은 저장 키에 다른 DTO 기록). 로그만으로는 확인 불가. UserService의 캐시 설정과 키 생성 코드 확인 필요.
[가설 검증]
[추정] UserService.getSummary와 통계 쪽 메서드가 같은 캐시 이름·키(userId)를 공유해, 한쪽이 넣은 값이 다른 쪽 반환 타입으로 캐스트되어 실패한다.
  getSummary와 StatisticsServiceImpl 모두 캐시 이름 "userSummary", 키 userId를 쓴다. 두 방향의 ClassCastException이 로그에 찍혀 교차 캐스트를 뒷받침한다. 반박 조건에 해당하지 않는다.
  근거: src/main/java/com/waytoearth/service/statistics/StatisticsServiceImpl.java:29 `@Cacheable(value = "userSummary", key = "#user.userId")`
  근거: src/main/java/com/waytoearth/service/user/UserService.java:188 `@Cacheable(value = "userSummary", key = "#userId")`
  근거: 로그 `13:57:02.746: ERROR c.w.exception.GlobalExceptionHandler : 예상치 못한 서버 오류 | java.lang.ClassCastExcepti…`
[미확정] 통계 쪽 코드가 @CachePut이나 CacheManager.put으로 사용자 요약 캐시에 RunningWeeklyStatsResponse를 직접 써 넣어, 요약 조회가 잘못된 타입을 읽는다.
  핵심 원인은 맞다. 통계 메서드가 userSummary 캐시에 같은 userId 키로 응답을 저장한다. 다만 쓰는 방식은 @CachePut이나 CacheManager.put이 아니라 @Cacheable이다. 이 세부가 어긋나 INSUFFICIENT다.
[반박] 배포 후 Redis 등 외부 캐시에 이전 버전이나 다른 타입으로 직렬화된 값이 남아 있어, 역직렬화·캐스트가 섞여 실패한다.
  캐시는 Caffeine 메모리 캐시뿐이고 설정 이력도 한 번뿐이다. 실패 원인은 같은 "userSummary" 캐시를 두 서비스가 다른 타입으로 공유하는 키 충돌로 보인다.
