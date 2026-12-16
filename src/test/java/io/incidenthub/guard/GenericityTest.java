package io.incidenthub.guard;

import org.junit.jupiter.api.Test;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.stream.Stream;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * 공용 코드(src/main/java)에 특정 서비스의 이름이 들어가면 실패한다.
 * 서비스마다 다른 값은 hub.yml 설정으로 빼야 한다. 사람이나 AI가 규칙을 지켰는지와 무관하게 기계가 막는다.
 * 금지어를 늘릴 때는 FORBIDDEN 에 한 줄만 더하면 된다.
 */
class GenericityTest {

    /** 첫 대상 서비스(WayToEarth)와 그 도메인에서 나온 이름. 소문자로 비교한다. */
    private static final List<String> FORBIDDEN = List.of(
            "waytoearth", "wte", "crew", "crews", "runningweekly", "usersummary",
            "statisticsserviceimpl", "outboxprocessor");

    @Test
    void 공용_자바_코드에_특정_서비스_이름이_없다() throws IOException {
        assertThat(scan(Path.of("src/main/java"), ".java"))
                .as("공용 코드에 서비스 이름이 있다. 설정(hub.yml)으로 빼라")
                .isEmpty();
    }

    @Test
    void 공용_설정과_프롬프트에도_특정_서비스_이름이_없다() throws IOException {
        // 서비스 설정은 hub.yml(예: examples/)에 둔다. application.yml과 프롬프트는 어느 서비스에도 쓰이는 값만 둔다.
        assertThat(scan(Path.of("src/main/resources"), ""))
                .as("공용 설정에 서비스 이름이 있다. hub.yml 예시로 옮겨라")
                .isEmpty();
    }

    private static List<String> scan(Path root, String suffix) throws IOException {
        List<String> hits = new ArrayList<>();
        try (Stream<Path> files = Files.walk(root)) {
            for (Path file : (Iterable<Path>) files.filter(Files::isRegularFile).filter(p -> p.toString().endsWith(suffix))::iterator) {
                List<String> lines = Files.readAllLines(file);
                for (int i = 0; i < lines.size(); i++) {
                    String line = lines.get(i);
                    for (String word : FORBIDDEN) {
                        if (containsWord(line, word)) {
                            hits.add(file + ":" + (i + 1) + " → " + word);
                        }
                    }
                }
            }
        }
        return hits;
    }

    /**
     * 단어 경계를 보되 카멜케이스도 경계로 본다(CrewStat 은 걸리고 screwdriver 는 안 걸린다).
     * 경계가 되는 것: 글자나 숫자가 아닌 문자, 또는 대문자 시작.
     */
    static boolean containsWord(String line, String word) {
        String lower = line.toLowerCase(Locale.ROOT);
        int from = 0;
        while (true) {
            int at = lower.indexOf(word, from);
            if (at < 0) {
                return false;
            }
            boolean leftOk = at == 0 || !Character.isLetterOrDigit(line.charAt(at - 1))
                    || Character.isUpperCase(line.charAt(at));
            int end = at + word.length();
            boolean rightOk = end >= line.length() || !Character.isLetterOrDigit(line.charAt(end))
                    || Character.isUpperCase(line.charAt(end));
            if (leftOk && rightOk) {
                return true;
            }
            from = at + 1;
        }
    }

    @Test
    void 경계_판정이_카멜케이스는_잡고_일반_단어는_놓아준다() {
        assertThat(containsWord("new CrewStatUpdater()", "crew")).isTrue();
        assertThat(containsWord("String crewId", "crew")).isTrue();
        assertThat(containsWord("screwdriver", "crew")).isFalse();
        assertThat(containsWord("String newText", "wte")).isFalse();
        assertThat(containsWord("com.waytoearth.Foo", "waytoearth")).isTrue();
    }
}
