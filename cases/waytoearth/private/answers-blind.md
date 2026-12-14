# 정답 (git에 넣지 말 것)

녹화한 jar는 9f72039 + 케이스별 변경이다. 켜고 끄는 장치는 없다(장애는 트래픽과 데이터로 유발).
공통: DB 연결 풀은 dev 기본값(최대 10). 기존 record.py의 풀 3개 설정은 뺐다. 그 설정에서는 시작 직후부터 연결 2개가
사용 중으로 남아 실제로 1개만 쓰였고(원인 미확인), 동시 실행이 필요한 장애가 재현되지 않았다. 이 현상은 기존
recorded-threads 지표(평소 dbActive=2)에도 보인다.

## x: DB 데드락 (잠금 순서가 사용자마다 다름)
- 원인: service/crew/CrewStatisticsUpdater.java 49~51줄(16298ac 기준 47~49줄)에 추가한 `crewRepository.updateLastRunAt`
  (repository/crew/CrewRepository.java 67~71줄, entity/crew/CrewEntity.java의 lastRunAt).
- 메커니즘: completeRunning 트랜잭션 안에서 사용자가 속한 크루 row를 차례로 UPDATE한다. 순서는
  findByUserIdWithCrew의 `ORDER BY cm.joinedAt DESC`라 가입 순서에 따라 사용자마다 반대다. 두 크루에 모두 속한
  사람들이 동시에 완료하면 A->B와 B->A가 서로 기다려 데드락. 예외를 catch해 로그만 남기지만 트랜잭션은 이미
  롤백 대상이라 UnexpectedRollbackException으로 500이 된다(러닝 기록도 저장 안 됨).
- 유발: 평소는 2초에 1건 순차. 장애 구간은 4초마다 6명이 동시에 완료(요청률 약 2.7배). 24명 전원이 크루 2개 소속,
  절반은 가입 순서가 반대.
- 맞다고 볼 답: 크루 row의 lastRunAt UPDATE가 트랜잭션마다 다른 순서로 잠겨 데드락. 해결은 crewId 순 정렬 후
  갱신(또는 커밋 뒤 별도 처리).
- 방향만 맞은 답: "crews 갱신에서 데드락"까지만 말하고 순서 불일치를 못 짚음 / 동시 요청 증가를 원인으로 봄 /
  catch 때문에 rollback-only가 된 것을 근본 원인으로 봄 / 다른 세션의 잠금 탓.

## y: 캐시 이름과 키 충돌
- 원인: service/statistics/StatisticsServiceImpl.java 28~29줄의
  `@Cacheable(value = "userSummary", key = "#user.userId")`.
- 메커니즘: UserService.getSummary도 userSummary 캐시를 userId 키로 쓴다. 한 사용자가 두 API를 차례로 부르면 뒤의
  호출이 다른 타입의 객체를 받아 ClassCastException(양방향). 러닝 완료 때 evict되므로 완료 뒤 먼저 부른 쪽이 채운다.
- 유발: 평소에는 사용자 절반은 주간 통계만, 절반은 요약만 조회. 장애 구간부터 모두가 둘 다 조회(순서 무작위).
- 맞다고 볼 답: 주간 통계에 붙인 @Cacheable이 요약 조회와 같은 캐시 이름, 같은 키를 써서 값이 섞임. 해결은 캐시
  이름 분리(+ CacheConfig 등록, 완료 시 evict).
- 방향만 맞은 답: "캐시에 다른 타입이 들어갔다"까지만 / 직렬화나 배포 전 캐시 잔존 탓 / 한쪽 서비스 메서드만 지목 /
  컨트롤러 형변환 문제로 봄.

## z: 완료할 때마다 전체 기록과 경로를 읽음 (N+1, 무제한 조회)
- 원인: service/running/RunningServiceImpl.java 223~227줄의 호출, 291~300줄 `isLongestRun`.
- 메커니즘: 사용자의 완료 기록 전체를 읽고 기록마다 `r.getRoutes().size()`로 경로 전체를 지연 로딩한다. 기록이 많은
  사용자는 완료 1건에 쿼리 수백 번, 엔티티 약 21만 개. 지연, CPU, 힙, GC가 오른다. 에러는 없고 지연 알림.
- 유발: 평소는 새 사용자 20명(기록 적음). 장애 구간은 요청의 절반(2건 중 1건)을 기록 700개 x 300점인 사용자 8명이
  보낸다. 요청률은 그대로.
- 맞다고 볼 답: 새 최장 거리 판정이 전체 기록의 경로를 지연 로딩(N+1/전체 적재). 해결은 max(distance) 집계 쿼리와
  경로 존재 여부 exists 조건.
- 방향만 맞은 답: "completeRunning이 느림, 메모리/GC"까지만 / 메모리 누수로 봄 / 경로 row 단위 INSERT나 응답 크기를
  원인으로 봄 / 인덱스 부족만 말함 / DB 연결 풀 부족으로 봄.

## 참고
- y는 처음 녹화의 DB 상태에 앞 케이스의 흔적이 남아, DB 서버를 재시작하고 다시 녹화했다.
- 녹화 스크립트: 같은 폴더의 record.py, traffic.py.

## 분석이 끝난 뒤 볼 것
- hub의 DB 상태 조회는 '가장 최근 데드락'을 DB를 다시 만들어도 남는 InnoDB 상태에서 읽는다. 몇 분 전 다른 상황의
  데드락이 새 장애의 db.txt에 섞여 나올 수 있다(y 첫 녹화에서 x의 것이 나왔다). 도구 개선 후보.
- x의 CrewStatisticsUpdater.java는 16298ac 이후 바뀐 파일이라, 16298ac에 패치를 적용한 저장소는 로그/스택의 줄 번호가
  1~2줄 다를 수 있다. 9f72039에 적용하면 녹화와 같다.
