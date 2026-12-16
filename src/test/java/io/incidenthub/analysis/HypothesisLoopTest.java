package io.incidenthub.analysis;

import io.incidenthub.ai.Model;
import io.incidenthub.analysis.HypothesisLoop.Grade;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import tools.jackson.databind.json.JsonMapper;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.atomic.AtomicBoolean;

import static org.assertj.core.api.Assertions.assertThat;

class HypothesisLoopTest {

    private static final String PLAN = """
            {"hypotheses":[
             {"claim":"나눗셈에 반올림 설정이 없음","refute_if":"RoundingMode가 있음","queries":[{"tool":"read","arg":"Stat.java","line":3}]},
             {"claim":"권한이 없음","refute_if":"권한 오류가 로그에 없음","queries":[{"tool":"logs","arg":"denied"}]},
             {"claim":"알 수 없는 것","refute_if":"-","queries":[{"tool":"search","arg":"divide"}]}]}""";

    @TempDir
    Path repo;

    private final List<String> inputs = new CopyOnWriteArrayList<>();
    private final JsonMapper json = new JsonMapper();
    private String refutation = "[{\"source\":\"log\",\"path\":\"\",\"line\":0,\"quote\":\"ArithmeticException\"}]";

    @BeforeEach
    void repository() throws Exception {
        Path dir = Files.createDirectories(repo.resolve("src/main/java/a"));
        Files.writeString(dir.resolve("Stat.java"), "package a;\nclass Stat {\n  Object avg() { return sum.divide(distance); }\n}\n");
        Files.writeString(repo.resolve(".env"), "divide=SHOULD_NOT_APPEAR\n");
        git("init", "-q");
        git("add", "-A");
        git("-c", "user.name=t", "-c", "user.email=t@t", "commit", "-q", "-m", "init");
    }

    @Test
    void 근거가_부족한_가설만_다시_조사하고_인용으로_등급을_정한다() {
        var result = new HypothesisLoop(model(new AtomicBoolean(), "return sum.divide(distance);"), 12)
                .analyze("ArithmeticException\n  at a.Stat.avg(Stat.java:3)", evidence());

        assertThat(result.rounds()).isEqualTo(3);
        // 가설 1회, 첫 판정 3회, 근거 부족 1건을 2번 더
        assertThat(result.calls()).isEqualTo(6);
        assertThat(result.findings()).extracting(HypothesisLoop.Finding::grade)
                .containsExactly(Grade.추정, Grade.미확정, Grade.반박);
        assertThat(inputs.getFirst()).contains("[코드] src/main/java/a/Stat.java", "[최근 변경]").doesNotContain("SHOULD_NOT_APPEAR");
        assertThat(String.join("", inputs)).doesNotContain("SHOULD_NOT_APPEAR");
    }

    @Test
    void 없는_글을_인용하면_미확정이고_한_번_실패해도_이어서_끝낸다() {
        var result = new HypothesisLoop(model(new AtomicBoolean(true), "setScale(2, HALF_UP) 누락된 줄"), 12)
                .analyze("ArithmeticException", evidence());

        assertThat(result.findings()).noneMatch(f -> f.grade() == Grade.확정 || f.grade() == Grade.추정);
        assertThat(result.text()).contains("인용한 근거를 확인하지 못함");
    }

    @Test
    void 근거_없이_반박하면_지우지_않고_미확정으로_둔다() {
        refutation = "[]";

        var result = new HypothesisLoop(model(new AtomicBoolean(), "return sum.divide(distance);"), 12)
                .analyze("ArithmeticException\n  at a.Stat.avg(Stat.java:3)", evidence());

        assertThat(result.findings()).noneMatch(f -> f.grade() == Grade.반박 || f.grade() == Grade.확정);
        assertThat(result.text()).contains("반박할 근거를 대지 못함: 권한 오류 없음");
    }

    @Test
    void diff_기호를_붙인_인용과_줄_번호가_붙은_경로를_받아들인다() {
        Evidence evidence = evidence();

        assertThat(evidence.exists(new Evidence.Citation("diff", "Stat.java", 0, "+  Object avg() { return sum.divide(distance); }"))).isTrue();
        assertThat(evidence.exists(new Evidence.Citation("code", "Stat.java", 3, "3: Object avg() { return sum.divide(distance); }"))).isTrue();
        assertThat(evidence.run(new Evidence.Query("read", "Stat.java 2-3", 0))).contains("3:   Object avg()");
    }

    @Test
    void 호출_상한을_넘지_않는다() {
        var result = new HypothesisLoop(model(new AtomicBoolean(), "return sum.divide(distance);"), 4)
                .analyze("ArithmeticException", evidence());

        assertThat(result.calls()).isEqualTo(4);
    }

    @Test
    void 확정은_지금_다시_읽어_확인한_인용이_있을_때만_붙인다() {
        String lock = "트랜잭션 1이 crews PRIMARY 잠금을 기다림";
        var plan = """
                {"incident_type":"DB잠금_데드락","hypotheses":[
                 {"claim":"반대 순서로 crews 행 잠금","refute_if":"-","queries":[{"tool":"recheck","arg":"db"}]},
                 {"claim":"권한 문제","refute_if":"-","queries":[{"tool":"logs","arg":"denied"}]}]}""";
        for (boolean fresh : new boolean[]{true, false}) {
            Evidence evidence = Evidence.of(repo.toString(), "HEAD", null, null,
                            "ArithmeticException\n  at a.Stat.avg(Stat.java:3)", null, true, true)
                    .with(java.util.Map.of("db", lock + "\n"))
                    .recheckWith(source -> fresh ? lock + "\n" : "");
            Model model = (system, input, schema) -> {
                String body;
                if (!input.contains("[가설]")) {
                    body = plan;
                } else if (input.contains("[가설]\n반대")) {
                    body = """
                            {"verdict":"SUPPORTED","reason":"순환","next_queries":[],"citations":[
                             {"source":"db","path":"","line":0,"quote":"%s"},
                             {"source":"code","path":"src/main/java/a/Stat.java","line":3,"quote":"return sum.divide(distance);"}]}""".formatted(lock);
                } else {
                    body = """
                            {"verdict":"REFUTED","reason":"권한 오류 없음","next_queries":[],"citations":%s}""".formatted(refutation);
                }
                return new Model.Reply(json.readTree(body), 1, 1);
            };

            var result = new HypothesisLoop(model, 12).analyze("Deadlock found", evidence);

            assertThat(result.type()).isEqualTo("DB잠금_데드락");
            assertThat(result.findings().getFirst().grade()).isEqualTo(fresh ? Grade.확정 : Grade.추정);
            if (!fresh) {
                assertThat(result.text()).contains("지금 다시 읽어 확인하지 못해 추정으로 둠");
            }
        }
    }

    @Test
    void 필수_근거가_결측이면_확정이_될_가설도_추정으로_두고_현황을_보인다() {
        String lock = "트랜잭션 1이 crews PRIMARY 잠금을 기다림";
        var plan = """
                {"incident_type":"커넥션풀_스레드","hypotheses":[
                 {"claim":"반대 순서로 crews 행 잠금","refute_if":"-","queries":[{"tool":"recheck","arg":"db"}]},
                 {"claim":"권한 문제","refute_if":"-","queries":[{"tool":"logs","arg":"denied"}]}]}""";
        Evidence evidence = Evidence.of(repo.toString(), "HEAD", null, null,
                        "ArithmeticException\n  at a.Stat.avg(Stat.java:3)", null, true, true)
                .with(java.util.Map.of("db", lock + "\n"))
                .recheckWith(source -> lock + "\n");
        Model model = (system, input, schema) -> {
            String body;
            if (!input.contains("[가설]")) {
                body = plan;
            } else if (input.contains("[가설]\n반대")) {
                body = """
                        {"verdict":"SUPPORTED","reason":"순환","next_queries":[],"citations":[
                         {"source":"db","path":"","line":0,"quote":"%s"},
                         {"source":"code","path":"src/main/java/a/Stat.java","line":3,"quote":"return sum.divide(distance);"}]}""".formatted(lock);
            } else {
                body = """
                        {"verdict":"REFUTED","reason":"권한 오류 없음","next_queries":[],"citations":%s}""".formatted(refutation);
            }
            return new Model.Reply(json.readTree(body), 1, 1);
        };

        var result = new HypothesisLoop(model, 12).analyze("Deadlock found", evidence);

        // 유형이 커넥션풀_스레드이면 스레드 덤프와 지표가 필요한데 둘 다 없다.
        assertThat(result.findings().getFirst().grade()).isEqualTo(Grade.추정);
        assertThat(result.text()).contains("필수 근거 결측(thread, metric)이라 추정으로 둠")
                .contains("근거 현황: 있음 [], 결측 [thread, metric]");
    }

    @Test
    void 확정에_코드_설명은_스레드나_DB가_원인을_직접_보일_때만_생략한다() {
        String lock = "트랜잭션 1이 crews PRIMARY 잠금을 기다림";
        var plan = """
                {"incident_type":"DB잠금_데드락","hypotheses":[
                 {"claim":"반대 순서로 crews 행 잠금","refute_if":"-","queries":[{"tool":"recheck","arg":"%1$s"}]},
                 {"claim":"권한 문제","refute_if":"-","queries":[{"tool":"logs","arg":"denied"}]}]}""";
        for (String source : new String[]{"db", "metric"}) {
            Evidence evidence = Evidence.of(repo.toString(), "HEAD", null, null,
                            "ArithmeticException\n  at a.Stat.avg(Stat.java:3)", null, true, true)
                    .with(java.util.Map.of(source, lock + "\n"))
                    .recheckWith(name -> lock + "\n");
            Model model = (system, input, schema) -> {
                String body;
                if (!input.contains("[가설]")) {
                    body = plan.formatted(source);
                } else if (input.contains("[가설]\n반대")) {
                    body = """
                            {"verdict":"SUPPORTED","reason":"순환","next_queries":[],"citations":[
                             {"source":"%s","path":"","line":0,"quote":"%s"}]}""".formatted(source, lock);
                } else {
                    body = """
                            {"verdict":"REFUTED","reason":"권한 오류 없음","next_queries":[],"citations":%s}""".formatted(refutation);
                }
                return new Model.Reply(json.readTree(body), 1, 1);
            };

            var result = new HypothesisLoop(model, 12).analyze("Deadlock found", evidence);

            assertThat(result.findings().getFirst().grade()).isEqualTo(source.equals("db") ? Grade.확정 : Grade.추정);
        }
    }

    @Test
    void 가설과_상관없는_DB_상태는_원인을_직접_보였다고_보지_않는다() {
        String unrelated = "트랜잭션 7이 orders PRIMARY 잠금을 기다림";
        var plan = """
                {"incident_type":"DB잠금_데드락","hypotheses":[
                 {"claim":"반대 순서로 crews 행 잠금","refute_if":"-","queries":[{"tool":"recheck","arg":"db"}]},
                 {"claim":"권한 문제","refute_if":"-","queries":[{"tool":"logs","arg":"denied"}]}]}""";
        Evidence evidence = Evidence.of(repo.toString(), "HEAD", null, null,
                        "ArithmeticException\n  at a.Stat.avg(Stat.java:3)", null, true, true)
                .with(java.util.Map.of("db", unrelated + "\n"))
                .recheckWith(name -> unrelated + "\n");
        Model model = (system, input, schema) -> {
            String body;
            if (!input.contains("[가설]")) {
                body = plan;
            } else if (input.contains("[가설]\n반대")) {
                body = """
                        {"verdict":"SUPPORTED","reason":"순환","next_queries":[],"citations":[
                         {"source":"db","path":"","line":0,"quote":"%s"}]}""".formatted(unrelated);
            } else {
                body = """
                        {"verdict":"REFUTED","reason":"권한 오류 없음","next_queries":[],"citations":%s}""".formatted(refutation);
            }
            return new Model.Reply(json.readTree(body), 1, 1);
        };

        var result = new HypothesisLoop(model, 12).analyze("Deadlock found", evidence);

        assertThat(result.findings().getFirst().grade()).isEqualTo(Grade.추정);
    }

    private Evidence evidence() {
        return Evidence.of(repo.toString(), "HEAD", null, null, "ArithmeticException\n  at a.Stat.avg(Stat.java:3)", null, true, true);
    }

    private Model model(AtomicBoolean failOnce, String quote) {
        return (system, input, schema) -> {
            inputs.add(input);
            String body;
            if (!input.contains("[가설]")) {
                body = PLAN;
            } else if (failOnce.getAndSet(false)) {
                throw new IllegalStateException("일시 실패");
            } else if (input.contains("[가설]\n나눗셈")) {
                body = """
                        {"verdict":"SUPPORTED","reason":"반올림 없이 나눔","next_queries":[],
                         "citations":[{"source":"code","path":"src/main/java/a/Stat.java","line":3,"quote":"%s"}]}""".formatted(quote);
            } else if (input.contains("[가설]\n권한")) {
                body = """
                        {"verdict":"REFUTED","reason":"권한 오류 없음","next_queries":[],
                         "citations":%s}""".formatted(refutation);
            } else {
                body = """
                        {"verdict":"INSUFFICIENT","reason":"모름","citations":[],"next_queries":[{"tool":"history","arg":"Stat.java"}]}""";
            }
            return new Model.Reply(json.readTree(body), 100, 10);
        };
    }

    private void git(String... args) throws IOException, InterruptedException {
        var command = new java.util.ArrayList<>(List.of("git", "-C", repo.toString()));
        command.addAll(List.of(args));
        assertThat(new ProcessBuilder(command).inheritIO().start().waitFor()).isZero();
    }
}
