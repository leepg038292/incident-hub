package io.incidenthub.analysis;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.TimeUnit;
import java.util.regex.Pattern;

/** 대상 서비스의 git 저장소를 읽기만 한다. 커밋된 파일만 보이고, 비밀 값이 있을 만한 파일은 열지 않는다. */
final class CodeRepo {

    private static final Pattern SECRET_FILE =
            Pattern.compile("(?i)(^|/)(\\.env[^/]*|[^/]*\\.(pem|key|p12|jks|keystore)|[^/]*(secret|credential)[^/]*\\.(json|ya?ml|properties))$");

    private final Path dir;
    private final String ref;
    private final List<String> files;

    private CodeRepo(Path dir, String ref) {
        this.dir = dir;
        this.ref = ref;
        this.files = git("ls-tree", "-r", "--name-only", ref).lines()
                .filter(file -> !SECRET_FILE.matcher(file).find()).toList();
    }

    /** 장애가 난 커밋(release)이 저장소에 있으면 그것을, 없으면 설정의 ref를 읽는다. */
    static CodeRepo open(String repo, String configuredRef, String release) {
        Path dir = Path.of(repo);
        String ref = release != null && release.matches("[0-9a-f]{7,40}") && exists(dir, release)
                ? release : configuredRef;
        if (!ref.matches("[A-Za-z0-9_][A-Za-z0-9_./-]*")) {
            throw new IllegalArgumentException("ref 형식이 아님: " + ref);
        }
        return new CodeRepo(dir, ref);
    }

    private static boolean exists(Path dir, String commit) {
        return run(dir, "cat-file", "-e", commit + "^{commit}") != null;
    }

    String ref() {
        return ref;
    }

    private static final Map<String, CodeGraph> GRAPHS = new ConcurrentHashMap<>();

    /** 이 커밋의 자바 소스로 만든 연결 지도. 커밋마다 한 번만 만든다. */
    CodeGraph graph() {
        String commit = git("rev-parse", ref).strip();
        return GRAPHS.computeIfAbsent(dir + "@" + commit, key -> {
            Map<String, String> sources = new LinkedHashMap<>();
            files.stream().filter(f -> f.endsWith(".java") && !f.contains("src/test/"))
                    .forEach(f -> sources.put(f, git("show", commit + ":" + f)));
            return CodeGraph.of(sources);
        });
    }

    /** 경로 전체나 끝부분으로 파일 하나를 찾는다. 저장소 밖 경로는 목록에 없으므로 열리지 않는다. */
    String resolve(String path) {
        if (path == null || path.isBlank()) {
            return null;
        }
        return files.stream().filter(file -> file.equals(path) || file.endsWith("/" + path))
                .findFirst().orElse(null);
    }

    List<String> lines(String path) {
        String file = resolve(path);
        return file == null ? List.of() : git("show", ref + ":" + file).lines().toList();
    }

    String read(String path, int line, int around) {
        String file = resolve(path);
        if (file == null) {
            return "(그런 파일이 없음)";
        }
        List<String> all = lines(file);
        int from = Math.max(1, line - around);
        int to = Math.min(all.size(), line <= 0 ? 80 : line + around);
        StringBuilder out = new StringBuilder(file + "\n");
        for (int n = from; n <= to; n++) {
            out.append(n).append(": ").append(all.get(n - 1)).append('\n');
        }
        return out.toString();
    }

    String search(String text) {
        if (text == null || text.length() < 3) {
            return "(검색어가 너무 짧음)";
        }
        List<String> hits = new ArrayList<>();
        git("grep", "-n", "-I", "-F", "-e", text, ref).lines()
                .map(hit -> hit.substring(ref.length() + 1))
                .filter(hit -> !SECRET_FILE.matcher(hit.substring(0, hit.indexOf(':'))).find())
                .limit(30)
                .forEach(hits::add);
        return hits.isEmpty() ? "(결과 없음)" : String.join("\n", hits);
    }

    /** 이 파일을 최근에 바꾼 커밋 3개와 그 diff */
    String history(String path) {
        String file = resolve(path);
        if (file == null) {
            return "(그런 파일이 없음)";
        }
        String log = git("log", "-n", "3", "-p", "--no-ext-diff", "--no-textconv", "--date=short",
                "--format=commit %h %ad %s", ref, "--", file);
        return log.length() > 4000 ? log.substring(0, 4000) : log;
    }

    private String git(String... args) {
        String out = run(dir, args);
        return out == null ? "" : out;
    }

    /** 실패하면 null. grep은 결과가 없어도 실패로 끝난다. */
    private static String run(Path dir, String... args) {
        List<String> command = new ArrayList<>(List.of("git", "--no-pager", "-C", dir.toString()));
        command.addAll(List.of(args));
        try {
            Path out = Files.createTempFile("hub-git", ".txt");
            try {
                Process process = new ProcessBuilder(command).redirectOutput(out.toFile())
                        .redirectError(ProcessBuilder.Redirect.DISCARD).start();
                if (!process.waitFor(20, TimeUnit.SECONDS)) {
                    process.destroyForcibly();
                    return null;
                }
                return process.exitValue() == 0
                        ? new String(Files.readAllBytes(out), StandardCharsets.UTF_8) : null;
            } finally {
                Files.deleteIfExists(out);
            }
        } catch (IOException e) {
            throw new IllegalStateException("git 실행 실패", e);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new IllegalStateException(e);
        }
    }
}
