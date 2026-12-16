package io.incidenthub.verify;

import io.incidenthub.ai.Model;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import tools.jackson.databind.json.JsonMapper;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Map;
import java.util.concurrent.atomic.AtomicReference;

import static org.assertj.core.api.Assertions.assertThat;

class ReproducerTest {

    private static final String LOG = "SQL Error: 1213, SQLState: 40001\nDeadlock found when trying to get lock";
    private final JsonMapper json = JsonMapper.builder().build();
    private final Reproducer.Config config = new Reproducer.Config("gradle:8-jdk21", "", "gradle test --tests {class}",
            "mariadb:11", Map.of("MARIADB_ROOT_PASSWORD", "x"), "/root/.gradle", 60, "1g");

    @TempDir
    Path source;

    private Model modelWith(String path, String content, String cannot) {
        return (system, input, schema) -> new Model.Reply(json.valueToTree(Map.of("path", path, "content", content,
                "cannot_reproduce", cannot)), 1, 1);
    }

    @Test
    void 같은_증상이_나면_재현됨이고_테스트는_쓴_파일_하나만_더한다() throws Exception {
        var seen = new AtomicReference<Sandbox.Spec>();
        Reproducer.Runner runner = (dir, spec) -> {
            seen.set(spec);
            assertThat(dir.resolve("src/test/java/repro/DeadlockTest.java")).exists();
            return new Sandbox.Outcome(true, 1, "Error: 1213-40001: Deadlock found when trying to get lock", "");
        };

        var result = new Reproducer(modelWith("src/test/java/repro/DeadlockTest.java", "class DeadlockTest {}", ""), runner)
                .reproduce(source, "반대 순서 잠금", LOG, config);

        assertThat(result.verdict()).isEqualTo(Reproducer.Verdict.재현됨);
        assertThat(seen.get().test()).isEqualTo("gradle test --tests repro.DeadlockTest");
        // 모델이 쓴 테스트는 네트워크가 열린 준비 단계가 끝난 뒤에 들여놓도록 경로를 알려 준다.
        assertThat(seen.get().lateFile()).isEqualTo("src/test/java/repro/DeadlockTest.java");
    }

    @Test
    void 증상이_다르면_재현못함이고_반증이라고_하지_않는다() {
        Reproducer.Runner runner = (dir, spec) -> new Sandbox.Outcome(true, 0, "BUILD SUCCESSFUL", "");

        var result = new Reproducer(modelWith("src/test/java/repro/A.java", "class A {}", ""), runner)
                .reproduce(source, "가설", LOG, config);

        assertThat(result.verdict()).isEqualTo(Reproducer.Verdict.재현못함);
    }

    @Test
    void 격리_환경을_못_만들면_재현_실패가_아니라_확인불가다() {
        Reproducer.Runner runner = (dir, spec) -> new Sandbox.Outcome(false, -1, "", "Docker가 꺼져 있음");

        var result = new Reproducer(modelWith("src/test/java/repro/A.java", "class A {}", ""), runner)
                .reproduce(source, "가설", LOG, config);

        assertThat(result.verdict()).isEqualTo(Reproducer.Verdict.확인불가);
    }

    @Test
    void 허용되지_않는_경로의_테스트는_쓰지도_돌리지도_않는다() {
        Reproducer.Runner runner = (dir, spec) -> {
            throw new AssertionError("돌리면 안 됨");
        };
        for (String path : new String[]{"../evil/A.java", "src/main/java/A.java", "/etc/passwd", "src/test/java/../../A.java"}) {
            var result = new Reproducer(modelWith(path, "class A {}", ""), runner).reproduce(source, "가설", LOG, config);
            assertThat(result.verdict()).as(path).isEqualTo(Reproducer.Verdict.확인불가);
        }
        assertThat(source.toFile().list()).isEmpty();
    }

    @Test
    void 모델이_재현할_수_없다고_하면_재현못함이고_이유를_남긴다() {
        var result = new Reproducer(modelWith("", "", "외부 서비스가 필요함"), (d, s) -> {
            throw new AssertionError();
        }).reproduce(source, "가설", LOG, config);

        assertThat(result.verdict()).isEqualTo(Reproducer.Verdict.재현못함);
        assertThat(result.reason()).contains("외부 서비스가 필요함");
    }

    @Test
    void 장애에_비교할_증상이_없으면_재현됨으로_보지_않는다() {
        Reproducer.Runner runner = (dir, spec) -> new Sandbox.Outcome(true, 1, "Error: 1213 Deadlock found", "");

        var result = new Reproducer(modelWith("src/test/java/repro/A.java", "class A {}", ""), runner)
                .reproduce(source, "가설", "응답이 느림", config);

        assertThat(result.verdict()).isEqualTo(Reproducer.Verdict.재현못함);
    }

    @Test
    void 가설이_이름으로_말한_서비스_코드를_부르지_않는_재현은_인정하지_않는다() throws Exception {
        Files.createDirectories(source.resolve("src/main/java/a"));
        Files.writeString(source.resolve("src/main/java/a/CrewStatOutboxProcessor.java"), "class CrewStatOutboxProcessor {}");
        Reproducer.Runner runner = (dir, spec) -> new Sandbox.Outcome(true, 1, "Error: 1213-40001: Deadlock found", "");

        var generic = new Reproducer(modelWith("src/test/java/repro/A.java", "class A { /* JDBC만 씀 */ }", ""), runner)
                .reproduce(source, "완료 트랜잭션과 CrewStatOutboxProcessor.processOne이 반대 순서로 잠근다", LOG, config);
        var real = new Reproducer(modelWith("src/test/java/repro/B.java", "class B { void t() { new CrewStatOutboxProcessor(); } }", ""), runner)
                .reproduce(source, "완료 트랜잭션과 CrewStatOutboxProcessor.processOne이 반대 순서로 잠근다", LOG, config);

        assertThat(generic.verdict()).isEqualTo(Reproducer.Verdict.재현못함);
        assertThat(generic.reason()).contains("CrewStatOutboxProcessor");
        assertThat(real.verdict()).isEqualTo(Reproducer.Verdict.재현됨);
    }

    @Test
    void 주석에_이름만_적은_테스트는_그_코드를_부른_것으로_치지_않는다() {
        String commented = "class T { /* CrewStatOutboxProcessor.processOne 가설 */ // new CrewStatOutboxProcessor()\n"
                + "String s = \"CrewStatOutboxProcessor.processOne\"; Class<?> c = CrewStatOutboxProcessor.class; }";
        assertThat(Reproducer.uses(Reproducer.codeOnly(commented), "CrewStatOutboxProcessor")).isFalse();
        assertThat(Reproducer.uses("var p = new CrewStatOutboxProcessor(repo);", "CrewStatOutboxProcessor")).isTrue();
        assertThat(Reproducer.uses("CrewStatOutboxProcessor.processOne(1L);", "CrewStatOutboxProcessor")).isTrue();
        assertThat(Reproducer.uses("@Autowired CrewStatOutboxProcessor processor;", "CrewStatOutboxProcessor")).isTrue();
    }

    @Test
    void 가설이_말한_클래스와_그것이_import하는_같은_저장소_클래스의_소스를_모델에_준다() throws Exception {
        Files.createDirectories(source.resolve("src/main/java/a/b"));
        Files.writeString(source.resolve("src/main/java/a/CrewStatOutboxProcessor.java"),
                "package a;\nimport a.b.CrewRepository;\nimport java.util.List;\nclass CrewStatOutboxProcessor { }");
        Files.writeString(source.resolve("src/main/java/a/b/CrewRepository.java"), "package a.b;\ninterface CrewRepository { }");
        Files.writeString(source.resolve("src/main/java/a/Other.java"), "package a;\nclass Other { }");

        String text = Reproducer.relatedSources(source, java.util.Set.of("CrewStatOutboxProcessor"));

        assertThat(text).contains("[소스 a.CrewStatOutboxProcessor]", "[소스 a.b.CrewRepository]").doesNotContain("Other");
    }

    @Test
    void 문자열_안의_슬래시_두개는_주석으로_읽지_않는다() {
        String code = Reproducer.codeOnly("String url = \"jdbc:mariadb://db:3306/x\";\nFoo f = new Foo(url); // 주석 Bar\n");
        org.junit.jupiter.api.Assertions.assertTrue(Reproducer.uses(code, "Foo"));
        org.junit.jupiter.api.Assertions.assertFalse(Reproducer.uses(code, "Bar"));
    }

    @Test
    void 오류_번호나_데드락_문구를_문자열로_적은_테스트는_재현으로_인정하지_않는다() {
        String log = "java.sql.SQLTransactionRollbackException: (conn=9) Deadlock found when trying to get lock errorCode 1213";
        assertThat(Reproducer.printsSymptom("System.out.println(\"Error: 1213-40001: Deadlock found\");", log)).isNotNull();
        assertThat(Reproducer.printsSymptom("System.out.println(\"code \" + 1213);", log)).isNull();
        assertThat(Reproducer.printsSymptom("// Deadlock found 1213 는 주석\nSystem.out.println(\"Error: \" + e.getErrorCode());", log)).isNull();
        assertThat(Reproducer.printsSymptom("log(\"java.sql.SQLTransactionRollbackException 발생\");", log)).isNotNull();
        assertThat(Reproducer.printsSymptom("log(\"SQLTransactionRollbackException: 잠금\");", log)).isNotNull();
        // 예외가 나지 않았다는 실패 메시지는 증상 위조가 아니다
        assertThat(Reproducer.printsSymptom("throw new AssertionError(\"SQLTransactionRollbackException이 발생하지 않았다\");", log)).isNull();
    }

    @Test
    void 같은_가설을_여러_번_돌려_모두_재현돼야_재현됨이다() {
        var ok = new Reproducer.Result(Reproducer.Verdict.재현됨, "같은 증상");
        var no = new Reproducer.Result(Reproducer.Verdict.재현못함, "증상이 다름");
        var na = new Reproducer.Result(Reproducer.Verdict.확인불가, "Docker 꺼짐");
        assertThat(Reproducer.combine(java.util.List.of(ok, ok, ok)).verdict()).isEqualTo(Reproducer.Verdict.재현됨);
        var mixed = Reproducer.combine(java.util.List.of(ok, no));
        assertThat(mixed.verdict()).isEqualTo(Reproducer.Verdict.재현못함);
        assertThat(mixed.reason()).contains("2번 중 1번만");
        assertThat(Reproducer.combine(java.util.List.of(no)).verdict()).isEqualTo(Reproducer.Verdict.재현못함);
        assertThat(Reproducer.combine(java.util.List.of(na, na)).verdict()).isEqualTo(Reproducer.Verdict.확인불가);
    }

    @Test
    void 서비스가_적어_준_소스는_모델_입력에_들어간다(@org.junit.jupiter.api.io.TempDir java.nio.file.Path dir) throws Exception {
        java.nio.file.Files.createDirectories(dir.resolve("src/main/java/a/entity"));
        java.nio.file.Files.writeString(dir.resolve("src/main/java/a/entity/Crew.java"), "class Crew { Long id; }");
        java.nio.file.Files.writeString(dir.resolve("secret.txt"), "비밀");
        String out = Reproducer.extraSources(dir, java.util.List.of("src/main/java/a/entity", "../etc", "secret.txt", "없는/경로"));
        assertThat(out).contains("class Crew").doesNotContain("비밀");
    }

    @Test
    void 컴파일_실패는_횟수에_세지_않고_다시_시도한다() throws Exception {
        var calls = new java.util.concurrent.atomic.AtomicInteger();
        Reproducer.Runner runner = (dir, spec) -> {
            // 첫 시도는 컴파일 실패, 이후는 같은 증상
            if (calls.incrementAndGet() == 1) {
                return new Sandbox.Outcome(true, 1, "Execution failed for task ':compileTestJava'. FAILED", "");
            }
            return new Sandbox.Outcome(true, 1, "Error: 1213-40001: Deadlock found when trying to get lock", "");
        };
        var cfg = new Reproducer.Config("img", null, "gradle test --tests {class}", null, java.util.Map.of(), null, 60, "1g",
                java.util.List.of(), "", 2);
        var result = new Reproducer(modelWith("src/test/java/repro/DeadlockTest.java", "class DeadlockTest {}", ""), runner)
                .reproduceRepeated(() -> java.nio.file.Files.createTempDirectory("t"), "반대 순서 잠금", LOG, cfg);
        assertThat(result.verdict()).isEqualTo(Reproducer.Verdict.재현됨);
        assertThat(calls.get()).isEqualTo(3);
    }

    @Test
    void 컴파일만_계속_실패하면_확인불가다() throws Exception {
        Reproducer.Runner runner = (dir, spec) -> new Sandbox.Outcome(true, 1, "task ':compileTestJava' FAILED", "");
        var cfg = new Reproducer.Config("img", null, "t {class}", null, java.util.Map.of(), null, 60, "1g", java.util.List.of(), "", 2);
        var result = new Reproducer(modelWith("src/test/java/repro/DeadlockTest.java", "class DeadlockTest {}", ""), runner)
                .reproduceRepeated(() -> java.nio.file.Files.createTempDirectory("t"), "가설", LOG, cfg);
        assertThat(result.verdict()).isEqualTo(Reproducer.Verdict.확인불가);
    }

    @Test
    void 가설에_나온_DTO를_직접_부르지_않아도_서비스를_거치면_인정한다() throws Exception {
        java.nio.file.Files.createDirectories(source.resolve("src/main/java/a"));
        java.nio.file.Files.writeString(source.resolve("src/main/java/a/StatsService.java"), "class StatsService {}");
        java.nio.file.Files.writeString(source.resolve("src/main/java/a/StatsResponse.java"), "class StatsResponse {}");
        Reproducer.Runner runner = (dir, spec) -> new Sandbox.Outcome(true, 1, "java.lang.ClassCastException: x", "");
        String test = "class T { void t() { StatsService s = new StatsService(); Object o = s; } }";
        var ok = new Reproducer(modelWith("src/test/java/repro/T.java", test, ""), runner)
                .reproduce(source, "StatsResponse가 캐시에 섞인다", "java.lang.ClassCastException: x", config);
        assertThat(ok.verdict()).isEqualTo(Reproducer.Verdict.재현됨);
        // 서비스 코드를 하나도 안 부르면 DTO만 말한 가설이라도 인정하지 않는다
        var no = new Reproducer(modelWith("src/test/java/repro/T.java", "class T { void t() { new Object(); } }", ""), runner)
                .reproduce(source, "StatsResponse가 캐시에 섞인다", "java.lang.ClassCastException: x", config);
        assertThat(no.verdict()).isEqualTo(Reproducer.Verdict.재현못함);
    }
}
