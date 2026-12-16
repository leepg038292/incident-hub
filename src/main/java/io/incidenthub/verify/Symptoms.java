package io.incidenthub.verify;

import java.util.LinkedHashSet;
import java.util.Set;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * 장애 증상과 재현 결과가 같은지를 코드가 비교한다. 모델의 "같아 보입니다"는 쓰지 않는다.
 * 비교하는 것은 DB 벤더 오류 번호, 그 오류 줄에 나온 테이블 이름, 예외 클래스 이름이다.
 */
public final class Symptoms {

    private static final Pattern EXCEPTION = Pattern.compile("\\b((?:[a-z][\\w]*\\.)*[A-Z]\\w*(?:Exception|Error))\\b");
    /** 1213 같은 벤더 오류 번호. "error code 1213", "ERROR 1213" 꼴을 읽는다. SQLSTATE는 같은 오류에 여러 번호가 겹쳐 비교하지 않는다. */
    private static final Pattern CODE = Pattern.compile("(?i)(?:error[ _-]?code|error|errno|vendor[ _-]?code)[: =]*\\(?(\\d{4,5})\\b");
    /** DB마다 문구가 다르다: MariaDB·MySQL "Deadlock found", PostgreSQL "deadlock detected", SQL Server "deadlock victim", Oracle ORA-00060. */
    static final Pattern DEADLOCK = Pattern.compile("(?i)deadlock (?:found|detected)|deadlock victim|deadlocked on|ORA-00060");
    /** 어디서나 나오는 이름은 증상이 같다는 증거가 못 된다. */
    private static final Set<String> GENERIC = Set.of("Exception", "RuntimeException", "Error", "Throwable",
            "InvocationTargetException", "UncheckedIOException", "CompletionException", "ExecutionException",
            "AssertionError", "NestedServletException", "ServletException", "TransactionSystemException",
            "JpaSystemException", "DataAccessException", "PersistenceException");

    private static final Pattern OBJECT = Pattern.compile("(?i)(?:table\\s+['`\"]?([\\w.]+)|`([\\w.]+)`)");

    /** objects는 오류 번호나 데드락 문구가 있는 줄에 나온 테이블 이름. 같은 번호라도 다른 테이블이면 같은 증상으로 보지 않으려고 둔다. */
    public record Signature(Set<String> codes, Set<String> exceptions, Set<String> objects) {
        public boolean empty() {
            return codes.isEmpty() && exceptions.isEmpty();
        }
    }

    public static Signature of(String text) {
        Set<String> codes = new LinkedHashSet<>();
        Set<String> exceptions = new LinkedHashSet<>();
        if (text == null) {
            return new Signature(codes, exceptions, new LinkedHashSet<>());
        }
        Matcher code = CODE.matcher(text);
        while (code.find()) {
            codes.add(code.group(1).toUpperCase());
        }
        if (DEADLOCK.matcher(text).find()) {
            codes.add("DEADLOCK");
        }
        Matcher exception = EXCEPTION.matcher(text);
        while (exception.find()) {
            String simple = exception.group(1).substring(exception.group(1).lastIndexOf('.') + 1);
            if (!GENERIC.contains(simple)) {
                exceptions.add(simple);
            }
        }
        Set<String> objects = new LinkedHashSet<>();
        for (String line : text.split("\\R")) {
            if (CODE.matcher(line).find() || DEADLOCK.matcher(line).find()) {
                Matcher object = OBJECT.matcher(line);
                while (object.find()) {
                    String name = object.group(1) != null ? object.group(1) : object.group(2);
                    objects.add(name.toLowerCase());
                }
            }
        }
        return new Signature(codes, exceptions, objects);
    }

    /**
     * 장애에 오류 번호가 있으면 재현에서도 모두 나와야 같다. 번호가 없으면 장애의 예외 이름 중 하나가
     * 재현에서 나와야 같다. 비교할 것이 하나도 없으면 같다고 하지 않는다.
     */
    public static boolean matches(String incident, String reproduced) {
        Signature expected = of(incident);
        Signature actual = of(reproduced);
        if (expected.empty()) {
            return false;
        }
        if (!expected.codes().isEmpty()) {
            if (!actual.codes().containsAll(expected.codes())) {
                return false;
            }
            // 장애 쪽 오류 줄에 테이블 이름이 있으면 재현에서도 그 이름 중 하나가 나와야 같은 증상이다.
            String lower = reproduced.toLowerCase();
            return expected.objects().isEmpty() || expected.objects().stream().anyMatch(lower::contains);
        }
        return expected.exceptions().stream().anyMatch(actual.exceptions()::contains);
    }

    private Symptoms() {
    }
}
