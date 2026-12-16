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

    private static final Pattern DATA_CARRIER = Pattern.compile("(Dto|DTO|Response|Request|Entity|Exception|Event|Command|Enum|Type|Status|Role)$");

    static final String COMPILE_FAILED = "재현 테스트가 컴파일되지 않음";

    /** 장애 때의 코드를 새 폴더에 풀어 주는 것. 시도마다 새로 받는다(이전 시도의 빌드 결과가 남지 않게). */
    public interface Exporter {
        Path get() throws IOException, InterruptedException;
    }

    /**
     * 같은 가설을 repeat번 재현해 본다. 모두 재현돼야 재현됨이다. 컴파일 실패는 횟수에 세지 않고 두 번까지 더 시도한다.
     * 한 번이라도 재현되지 않으면 거기서 멈춘다(어차피 합친 결과가 재현됨이 될 수 없다).
     */
    public Result reproduceRepeated(Exporter exporter, String claim, String incidentLog, Config config)
            throws IOException, InterruptedException {
        return reproduceRepeated(exporter, claim, incidentLog, config, null);
    }

    /** inspector는 매 시도가 끝난 뒤 폴더를 지우기 전에 불린다(모델이 쓴 테스트를 남겨 두는 용도). */
    public Result reproduceRepeated(Exporter exporter, String claim, String incidentLog, Config config,
                                    java.util.function.Consumer<Path> inspector) throws IOException, InterruptedException {
        java.util.List<Result> counted = new java.util.ArrayList<>();
        Result lastUncounted = null;
        int extra = 2;
        int attempts = 0;
        while (counted.size() < Math.max(1, config.repeat()) && attempts++ < Math.max(1, config.repeat()) + extra) {
            Path source = exporter.get();
            Result r;
            try {
                r = reproduce(source, claim, incidentLog, config);
                if (inspector != null) {
                    inspector.accept(source);
                }
            } finally {
                delete(source);
            }
            if (r.verdict() == Verdict.확인불가 && COMPILE_FAILED.equals(r.reason())) {
                lastUncounted = r;
                continue;
            }
            counted.add(r);
            if (r.verdict() != Verdict.재현됨) {
                break;
            }
        }
        return counted.isEmpty() ? (lastUncounted != null ? lastUncounted : new Result(Verdict.확인불가, "재현을 시도하지 못함"))
                : combine(counted);
    }

    public record Result(Verdict verdict, String reason) {
    }

    /** 격리 환경 설정. test 명령의 {class}는 쓴 테스트의 클래스 이름으로 바뀐다. */
    public record Config(String image, String prepare, String test, String dbImage, Map<String, String> dbEnv,
                         String cacheMount, int timeoutSeconds, String memory,
                         java.util.List<String> extraSources, String hint, int repeat) {
        public Config(String image, String prepare, String test, String dbImage, Map<String, String> dbEnv,
                      String cacheMount, int timeoutSeconds, String memory) {
            this(image, prepare, test, dbImage, dbEnv, cacheMount, timeoutSeconds, memory, java.util.List.of(), "", 1);
        }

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
        java.util.Set<String> named = namedClasses(claim, source);
        JsonNode body;
        try {
            body = model.ask(prompt(), input(claim, incidentLog, config, relatedSources(source, named) + extraSources(source, config.extraSources())), SCHEMA).body();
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
        String code = codeOnly(content);
        // 데이터를 담는 클래스(DTO 등)는 로직이 없으니 직접 부르지 않아도 된다. 로직이 있는 클래스만 불렀는지 본다.
        java.util.Set<String> required = new java.util.LinkedHashSet<>();
        for (String name : named) {
            if (!DATA_CARRIER.matcher(name).find()) {
                required.add(name);
            }
        }
        for (String name : required) {
            if (!uses(code, name)) {
                // 서비스 코드를 거치지 않는 일반 JDBC 데드락은 어느 가설로도 재현되므로, 가설의 코드를 부르지 않은 재현은 인정하지 않는다.
                return new Result(Verdict.재현못함, "재현 테스트가 가설이 말한 " + name + "을 부르지 않아 가설의 재현으로 인정하지 않음");
            }
        }
        if (required.isEmpty() && !usesAnyMainClass(code, source)) {
            return new Result(Verdict.재현못함, "재현 테스트가 저장소의 서비스 코드를 하나도 부르지 않아 가설의 재현으로 인정하지 않음");
        }
        String printed = printsSymptom(content, incidentLog);
        if (printed != null) {
            return new Result(Verdict.재현못함, "테스트가 장애 증상을 문자열로 직접 적어 두어 재현으로 인정하지 않음: " + printed);
        }
        String testClass = path.substring("src/test/java/".length(), path.length() - ".java".length()).replace('/', '.');
        Sandbox.Outcome outcome = runner.run(source, withLate(config.spec(testClass), path));
        if (!outcome.ran()) {
            return new Result(Verdict.확인불가, "격리 환경을 쓰지 못함: " + outcome.reason());
        }
        if (Symptoms.matches(incidentLog, outcome.output())) {
            return new Result(Verdict.재현됨, "격리 환경에서 장애와 같은 증상이 남 (" + testClass + ")");
        }
        boolean compileFailed = outcome.output().contains("compileTestJava") && outcome.output().contains("FAILED");
        if (compileFailed) {
            // 모델이 쓴 코드의 실수이지 가설이 맞지 않는다는 뜻이 아니므로 재현못함으로 세지 않는다.
            return new Result(Verdict.확인불가, COMPILE_FAILED);
        }
        return new Result(Verdict.재현못함, "격리 환경에서 장애와 같은 증상이 나지 않음 (종료 코드 " + outcome.exitCode() + ")");
    }

    /** 주석, 문자열, import를 뺀 코드. 주석에 이름만 적어 두고 부르지 않는 테스트를 가려내려고 쓴다. */
    private static final Pattern STRING_LITERAL = Pattern.compile("\"(?:\\\\.|[^\"\\\\\\n])*\"");

    /**
     * 테스트가 오류 번호나 데드락 문구를 문자열로 적어 출력하면 실제로 일어난 오류가 아니어도 증상이 같아 보인다.
     * 장애의 오류 번호, "deadlock found", 장애의 예외 이름이 문자열 안에 있으면 그 문자열을 돌려준다.
     */
    static String printsSymptom(String content, String incidentLog) {
        Symptoms.Signature expected = Symptoms.of(incidentLog);
        var matcher = STRING_LITERAL.matcher(content.replaceAll("(?s)/\\*.*?\\*/", " ").replaceAll("(?m)^\\s*//.*$", " "));
        while (matcher.find()) {
            String literal = matcher.group();
            String lower = literal.toLowerCase();
            if (Symptoms.DEADLOCK.matcher(literal).find()) {
                return literal;
            }
            for (String code : expected.codes()) {
                if (!code.equals("DEADLOCK") && literal.contains(code)) {
                    return literal;
                }
            }
            for (String name : expected.exceptions()) {
                // 예외 이름만 들어간 안내 문장("~가 발생하지 않았다")은 괜찮다. 오류 출력처럼 보이는 꼴(패키지가 붙었거나 이름 뒤에 콜론)만 막는다.
                if (Pattern.compile("(?:[a-z][\\w]*\\.)+" + Pattern.quote(name) + "|\\b" + Pattern.quote(name) + "\\s*:").matcher(literal).find()) {
                    return literal;
                }
            }
        }
        return null;
    }

    /** 같은 가설을 여러 번 돌린 결과를 하나로 합친다. 모두 재현돼야 재현됨이다. 모델이 매번 다른 테스트를 쓰므로 한 번의 성공은 믿지 않는다. */
    public static Result combine(java.util.List<Result> results) {
        long ok = results.stream().filter(r -> r.verdict() == Verdict.재현됨).count();
        long unavailable = results.stream().filter(r -> r.verdict() == Verdict.확인불가).count();
        if (ok == results.size()) {
            return new Result(Verdict.재현됨, results.size() + "번 모두 재현됨. " + results.getFirst().reason());
        }
        if (ok == 0 && unavailable == results.size()) {
            return results.getFirst();
        }
        if (ok == 0) {
            return results.stream().filter(r -> r.verdict() == Verdict.재현못함).findFirst().orElse(results.getFirst());
        }
        return new Result(Verdict.재현못함, results.size() + "번 중 " + ok + "번만 재현돼 일치하지 않아 인정하지 않음");
    }

    /** 서비스가 설정에 적어 둔 파일이나 폴더(src/main/java 아래 엔티티 등)의 소스. 모델이 포기하지 않고 테스트를 쓰는 데 필요한 것을 서비스가 직접 고른다. */
    static String extraSources(Path source, java.util.List<String> paths) {
        if (paths == null || paths.isEmpty()) {
            return "";
        }
        StringBuilder out = new StringBuilder();
        for (String raw : paths) {
            Path root;
            try {
                root = source.resolve(raw.strip()).normalize();
            } catch (java.nio.file.InvalidPathException e) {
                continue;
            }
            if (raw.isBlank() || !root.startsWith(source.normalize()) || !Files.exists(root)) {
                continue;
            }
            try (Stream<Path> walk = Files.walk(root)) {
                for (Path file : walk.filter(Files::isRegularFile).filter(p -> p.toString().endsWith(".java")).sorted().toList()) {
                    String text = Files.readString(file);
                    String block = "[소스 " + source.relativize(file) + "]\n" + (text.length() > 6000 ? text.substring(0, 6000) : text) + "\n";
                    if (out.length() + block.length() > 30000) {
                        return out.toString();
                    }
                    out.append(block);
                }
            } catch (IOException e) {
                log.warn("추가 소스를 읽지 못함 {} {}", raw, e.getMessage());
            }
        }
        return out.toString();
    }

    /** 테스트가 저장소 main 소스의 클래스를 적어도 하나는 만들거나 부르는가. */
    static boolean usesAnyMainClass(String code, Path source) {
        Path main = source.resolve("src/main/java");
        if (!Files.isDirectory(main)) {
            return true;
        }
        try (Stream<Path> walk = Files.walk(main)) {
            return walk.filter(Files::isRegularFile).map(p -> p.getFileName().toString()).filter(n -> n.endsWith(".java"))
                    .map(n -> n.substring(0, n.length() - 5)).filter(n -> !DATA_CARRIER.matcher(n).find())
                    .anyMatch(n -> uses(code, n));
        } catch (IOException e) {
            return true;
        }
    }

    private static Sandbox.Spec withLate(Sandbox.Spec s, String path) {
        return new Sandbox.Spec(s.image(), s.prepare(), s.test(), s.dbImage(), s.dbEnv(), s.cacheMount(),
                s.timeoutSeconds(), s.memory(), path);
    }

    static String codeOnly(String source) {
        // 한 번에 훑어야 한다: 문자열 안의 "//"를 주석으로, 주석 안의 따옴표를 문자열로 잘못 읽지 않는다.
        java.util.regex.Matcher m = Pattern.compile(
                "(?s)/\\*.*?\\*/|//[^\\n]*|\"(?:\\\\.|[^\"\\\\\\n])*\"|'(?:\\\\.|[^'\\\\\\n])*'").matcher(source);
        StringBuilder sb = new StringBuilder();
        while (m.find()) {
            String t = m.group();
            m.appendReplacement(sb, java.util.regex.Matcher.quoteReplacement(t.startsWith("\"") ? "\"\"" : t.startsWith("'") ? "''" : " "));
        }
        m.appendTail(sb);
        return sb.toString().replaceAll("(?m)^\\s*(?:import|package)\\s[^;]*;", " ");
    }

    /** 코드에서 그 클래스를 만들거나(new), 정적으로 부르거나, 변수로 받아 쓰는지. X.class만 적은 것은 부른 것이 아니다. */
    static boolean uses(String code, String name) {
        String n = Pattern.quote(name);
        return Pattern.compile("\\bnew\\s+" + n + "\\s*[(<]").matcher(code).find()
                || Pattern.compile("\\b" + n + "\\s*\\.\\s*(?!class\\b)\\w+").matcher(code).find()
                || Pattern.compile("\\b" + n + "\\s+\\w+\\s*[;=,)]").matcher(code).find();
    }

    /** 가설 문장에 이름이 나오고 저장소의 main 소스에 같은 이름의 파일이 있는 클래스. */
    static java.util.Set<String> namedClasses(String claim, Path source) {
        java.util.Set<String> found = new java.util.LinkedHashSet<>();
        var matcher = Pattern.compile("\\b[A-Z][A-Za-z0-9]{3,}\\b").matcher(claim);
        java.util.Set<String> candidates = new java.util.LinkedHashSet<>();
        while (matcher.find()) {
            candidates.add(matcher.group());
        }
        Path main = source.resolve("src/main/java");
        if (candidates.isEmpty() || !Files.isDirectory(main)) {
            return found;
        }
        try (Stream<Path> walk = Files.walk(main)) {
            walk.filter(Files::isRegularFile).map(p -> p.getFileName().toString())
                    .filter(n -> n.endsWith(".java")).map(n -> n.substring(0, n.length() - 5))
                    .filter(candidates::contains).forEach(found::add);
        } catch (IOException e) {
            log.warn("main 소스를 읽지 못함 {}", e.getMessage());
        }
        return found;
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

    /** 가설이 말한 클래스와, 그것이 import하는 같은 저장소의 클래스의 소스. 모델이 실제 클래스를 부르는 테스트를 쓰려면 시그니처가 필요하다. */
    static String relatedSources(Path source, java.util.Set<String> named) {
        Path main = source.resolve("src/main/java");
        if (named.isEmpty() || !Files.isDirectory(main)) {
            return "";
        }
        java.util.Map<String, Path> all = new java.util.LinkedHashMap<>();
        try (Stream<Path> walk = Files.walk(main)) {
            walk.filter(Files::isRegularFile).filter(p -> p.toString().endsWith(".java"))
                    .forEach(p -> all.put(main.relativize(p).toString().replace('/', '.').replaceAll("\\.java$", ""), p));
        } catch (IOException e) {
            return "";
        }
        java.util.Set<String> chosen = new java.util.LinkedHashSet<>();
        all.forEach((fqn, p) -> {
            if (named.contains(fqn.substring(fqn.lastIndexOf('.') + 1))) {
                chosen.add(fqn);
            }
        });
        for (String fqn : java.util.List.copyOf(chosen)) {
            try {
                var imports = Pattern.compile("(?m)^import\\s+([\\w.]+);").matcher(Files.readString(all.get(fqn)));
                while (imports.find()) {
                    if (all.containsKey(imports.group(1))) {
                        chosen.add(imports.group(1));
                    }
                }
            } catch (IOException e) {
                // 읽지 못한 파일은 건너뛴다
            }
        }
        StringBuilder out = new StringBuilder();
        for (String fqn : chosen) {
            try {
                String text = Files.readString(all.get(fqn));
                String block = "[소스 " + fqn + "]\n" + (text.length() > 8000 ? text.substring(0, 8000) : text) + "\n";
                if (out.length() + block.length() > 40000) {
                    break;
                }
                out.append(block);
            } catch (IOException e) {
                // 읽지 못한 파일은 건너뛴다
            }
        }
        return out.toString();
    }

    private static String input(String claim, String incidentLog, Config config, String sources) {
        String db = config.dbImage() == null || config.dbImage().isBlank() ? "DB 없음"
                : "DB 호스트 db, 환경 변수 이름 " + (config.dbEnv() == null ? "[]" : config.dbEnv().keySet());
        String log = incidentLog.length() > 4000 ? incidentLog.substring(0, 4000) : incidentLog;
        String hint = config.hint() == null || config.hint().isBlank() ? "" : "\n[서비스가 알려 준 테스트 작성 방법]\n" + config.hint();
        return "[재현할 가설]\n" + claim + "\n[테스트 환경]\n" + db + hint + "\n[장애 로그]\n" + log
                + (sources.isEmpty() ? "" : "\n[가설이 말한 클래스와 그것이 쓰는 클래스의 소스]\n" + sources);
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
