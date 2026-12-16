package io.incidenthub.verify;

import io.incidenthub.ai.Model;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import tools.jackson.databind.JsonNode;

import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Comparator;
import java.util.Map;
import java.util.concurrent.TimeUnit;
import java.util.regex.Pattern;
import java.util.stream.Stream;

/**
 * L2 재현 검증. 모델이 가설을 재현하는 테스트를 쓰고, 격리 환경에서 돌려, 장애와 같은 증상이 나는지 코드로 비교한다.
 * 같은 증상이 났다는 것은 그 메커니즘이 가능하다는 증명일 뿐이고, 같은 증상을 내는 다른 원인을 배제하지는 못한다.
 * 재현하지 못한 것은 반증이 아니다.
 */
public final class Reproducer {

    private static final Logger log = LoggerFactory.getLogger(Reproducer.class);
    private static final Pattern TEST_PATH = Pattern.compile("src/test/java/[\\w/]+\\.java");
    private static final int MAX_TEST_CHARS = 30000;
    private static final String SCHEMA = """
            {"type":"object","additionalProperties":false,"required":["path","content","cannot_reproduce"],"properties":{\
            "path":{"type":"string"},"content":{"type":"string"},"cannot_reproduce":{"type":"string"}}}""";

    public enum Verdict { 재현됨, 재현못함, 확인불가 }

    public record Result(Verdict verdict, String reason) {
    }

    /** 격리 환경 설정. test 명령의 {class}는 쓴 테스트의 클래스 이름으로 바뀐다. */
    public record Config(String image, String prepare, String test, String dbImage, Map<String, String> dbEnv,
                         String cacheMount, int timeoutSeconds, String memory) {
        Sandbox.Spec spec(String testClass) {
            return new Sandbox.Spec(image, prepare, test.replace("{class}", testClass), dbImage,
                    dbEnv == null ? Map.of() : dbEnv, cacheMount, timeoutSeconds, memory);
        }
    }

    public interface Runner {
        Sandbox.Outcome run(Path workdir, Sandbox.Spec spec);
    }

    private final Model model;
    private final Runner runner;

    public Reproducer(Model model, Runner runner) {
        this.model = model;
        this.runner = runner;
    }

    /** source는 장애 때의 코드를 풀어 놓은 폴더다. 이 폴더에 테스트 파일 하나만 더한다. */
    public Result reproduce(Path source, String claim, String incidentLog, Config config) {
        JsonNode body;
        try {
            body = model.ask(prompt(), input(claim, incidentLog, config), SCHEMA).body();
        } catch (RuntimeException e) {
            return new Result(Verdict.확인불가, "재현 테스트를 쓰지 못함: " + e.getMessage());
        }
        String path = text(body, "path");
        String content = text(body, "content");
        if (content.isBlank()) {
            String why = text(body, "cannot_reproduce");
            return new Result(Verdict.재현못함, why.isBlank() ? "재현 테스트를 쓰지 못함" : "가설대로 재현하기 어려움: " + why);
        }
        if (!TEST_PATH.matcher(path).matches() || path.contains("..")) {
            return new Result(Verdict.확인불가, "허용되지 않는 테스트 경로: " + path);
        }
        if (content.length() > MAX_TEST_CHARS) {
            return new Result(Verdict.확인불가, "재현 테스트가 너무 큼");
        }
        try {
            Path file = source.resolve(path).normalize();
            if (!file.startsWith(source.normalize())) {
                return new Result(Verdict.확인불가, "허용되지 않는 테스트 경로: " + path);
            }
            Files.createDirectories(file.getParent());
            Files.writeString(file, content, StandardCharsets.UTF_8);
        } catch (IOException e) {
            return new Result(Verdict.확인불가, "테스트 파일을 쓰지 못함: " + e.getMessage());
        }
        String testClass = path.substring("src/test/java/".length(), path.length() - ".java".length()).replace('/', '.');
        Sandbox.Outcome outcome = runner.run(source, config.spec(testClass));
        if (!outcome.ran()) {
            return new Result(Verdict.확인불가, "격리 환경을 쓰지 못함: " + outcome.reason());
        }
        if (Symptoms.matches(incidentLog, outcome.output())) {
            return new Result(Verdict.재현됨, "격리 환경에서 장애와 같은 증상이 남 (" + testClass + ")");
        }
        boolean compileFailed = outcome.output().contains("compileTestJava") && outcome.output().contains("FAILED");
        return new Result(Verdict.재현못함, compileFailed ? "재현 테스트가 컴파일되지 않음"
                : "격리 환경에서 장애와 같은 증상이 나지 않음 (종료 코드 " + outcome.exitCode() + ")");
    }

    /** 장애 때의 코드를 새 임시 폴더에 푼다. 쓴 뒤에는 delete로 지운다. */
    public static Path export(String repo, String ref) throws IOException, InterruptedException {
        Path dir = Files.createTempDirectory("hub-repro-src");
        Path tar = Files.createTempFile("hub-repro", ".tar");
        try {
            run(new ProcessBuilder("git", "-C", repo, "archive", "--format=tar", "-o", tar.toString(), ref));
            run(new ProcessBuilder("tar", "-xf", tar.toString(), "-C", dir.toString()));
            return dir;
        } catch (IOException | InterruptedException | RuntimeException e) {
            delete(dir);
            throw e;
        } finally {
            Files.deleteIfExists(tar);
        }
    }

    public static void delete(Path dir) {
        try (Stream<Path> walk = Files.walk(dir)) {
            walk.sorted(Comparator.reverseOrder()).forEach(p -> p.toFile().delete());
        } catch (IOException e) {
            log.warn("임시 폴더를 지우지 못함 {} {}", dir, e.getMessage());
        }
    }

    private static void run(ProcessBuilder builder) throws IOException, InterruptedException {
        builder.redirectErrorStream(true);
        Process process = builder.start();
        try (InputStream in = process.getInputStream()) {
            in.readAllBytes();
        }
        if (!process.waitFor(120, TimeUnit.SECONDS) || process.exitValue() != 0) {
            process.destroyForcibly();
            throw new IOException("명령 실패: " + String.join(" ", builder.command()));
        }
    }

    private static String input(String claim, String incidentLog, Config config) {
        String db = config.dbImage() == null || config.dbImage().isBlank() ? "DB 없음"
                : "DB 호스트 db, 환경 변수 " + (config.dbEnv() == null ? "{}" : config.dbEnv());
        String log = incidentLog.length() > 4000 ? incidentLog.substring(0, 4000) : incidentLog;
        return "[재현할 가설]\n" + claim + "\n[테스트 환경]\n" + db + "\n[장애 로그]\n" + log;
    }

    private static String text(JsonNode body, String field) {
        return body.path(field).asString("");
    }

    private static String prompt() {
        try (var in = Reproducer.class.getResourceAsStream("/analysis/repro-prompt.txt")) {
            return new String(in.readAllBytes(), StandardCharsets.UTF_8);
        } catch (IOException | NullPointerException e) {
            throw new IllegalStateException("repro-prompt.txt를 읽지 못함", e);
        }
    }
}
