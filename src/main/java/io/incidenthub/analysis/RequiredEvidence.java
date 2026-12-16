package io.incidenthub.analysis;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.function.Predicate;

/**
 * 장애 유형마다 "이게 없으면 확정하지 않는다"를 출처 이름으로 적은 표.
 * 출처가 없거나 구역에 "확인 불가"뿐이면 결측이다. 결측이 있으면 확정이 될 가설도 추정으로 둔다.
 * 이 표는 확정이 나가는 조건과 표시만 바꾼다. 맨 위 가설의 정확도를 올리는 장치가 아니다.
 * 서비스나 사례 이름은 쓰지 않는다. 유형은 모델이 고르므로, 잘못 고르면 다른 표가 적용된다.
 */
final class RequiredEvidence {

    /** 유형 → 필수 묶음. 한 묶음 안의 이름은 그중 하나만 있으면 된다. */
    private static final Map<String, List<List<String>>> TABLE = Map.of(
            "DB잠금_데드락", List.of(List.of("db"), List.of("code")),
            "커넥션풀_스레드", List.of(List.of("thread"), List.of("metric")),
            "느린쿼리_N+1", List.of(List.of("db"), List.of("code")),
            "메모리_GC", List.of(List.of("metric")),
            "서버_CPU_디스크", List.of(List.of("metric")),
            "코드_예외", List.of(List.of("log"), List.of("code")),
            "캐시_데이터불일치", List.of(List.of("code")),
            "외부호출_타임아웃", List.of(List.of("code"), List.of("log", "thread")),
            "배포_설정변경", List.of(List.of("diff")));

    /** 유형을 정하지 못했을 때 결측 목록에 들어가는 말. */
    static final String UNKNOWN_TYPE = "유형 미정";

    private RequiredEvidence() {
    }

    /** 비어 있는 필수 묶음. 묶음이 여럿이면 "a/b"처럼 대안을 슬래시로 붙인다. 유형을 모르면 UNKNOWN_TYPE 하나. */
    static List<String> missing(String type, Predicate<String> has) {
        List<List<String>> groups = TABLE.get(type);
        if (groups == null) {
            return List.of(UNKNOWN_TYPE);
        }
        List<String> out = new ArrayList<>();
        for (List<String> group : groups) {
            if (group.stream().noneMatch(has)) {
                out.add(String.join("/", group));
            }
        }
        return out;
    }

    /** 결과 맨 위에 붙일 한 줄. */
    static String line(String type, Predicate<String> has) {
        List<List<String>> groups = TABLE.get(type);
        if (groups == null) {
            return "근거 현황: 유형을 정하지 못해 필수 근거를 알 수 없음";
        }
        List<String> present = new ArrayList<>();
        for (List<String> group : groups) {
            group.stream().filter(has).findFirst().ifPresent(present::add);
        }
        List<String> missing = missing(type, has);
        return "근거 현황: 있음 [" + String.join(", ", present) + "], 결측 [" + String.join(", ", missing) + "]";
    }
}
