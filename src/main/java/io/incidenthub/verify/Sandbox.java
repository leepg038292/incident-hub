package io.incidenthub.verify;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.TimeUnit;

/**
 * 재현과 수정 검증을 돌리는 일회용 격리 환경.
 * 준비 단계(라이브러리 내려받기)에는 네트워크를 열되 비밀 정보를 넣지 않고,
 * 실행 단계는 바깥으로 나가는 길이 없는 내부 네트워크에서 빈 DB 하나만 보게 한다.
 * 끝나면 컨테이너와 네트워크를 모두 지운다. 캐시 볼륨만 남긴다.
 */
public final class Sandbox {

    /**
     * @param image      실행 이미지(JDK와 빌드 도구가 든 것). 예: gradle:8-jdk21
     * @param prepare    네트워크가 열린 상태에서 한 번 실행할 명령. 예: gradle testClasses. 비우면 건너뛴다
     * @param test       네트워크가 막힌 상태에서 실행할 명령
     * @param dbImage    빈 DB 이미지. 비우면 DB 없이 실행한다. 실행 환경에서는 호스트 이름 db로 보인다
     * @param dbEnv      DB 컨테이너 환경 변수(테스트용 값만)
     * @param cacheMount 빌드 캐시를 둘 컨테이너 안 경로. 예: /root/.gradle
     */
    public record Spec(String image, String prepare, String test, String dbImage, Map<String, String> dbEnv,
                       String cacheMount, int timeoutSeconds, String memory, String lateFile) {
        public Spec(String image, String prepare, String test, String dbImage, Map<String, String> dbEnv,
                    String cacheMount, int timeoutSeconds, String memory) {
            this(image, prepare, test, dbImage, dbEnv, cacheMount, timeoutSeconds, memory, null);
        }
    }

    /** ran이 false면 환경을 만들지 못한 것이다. 그 경우 재현 실패와 구분해 "확인 불가"로 다룬다. */
    public record Outcome(boolean ran, int exitCode, String output, String reason) {
    }

    private static final int OUTPUT_LIMIT = 30000;

    public Outcome run(Path workdir, Spec spec) {
        String id = "hubrepro-" + UUID.randomUUID().toString().substring(0, 8);
        String network = id + "-net";
        String db = id + "-db";
        String cache = id.substring(0, 12) + "-cache-" + Math.abs(spec.image().hashCode());
        try {
            if (!docker(10, "network", "create", "--internal", network).ok()) {
                return new Outcome(false, -1, "", "격리 네트워크를 만들지 못함 (Docker가 켜져 있는지 확인)");
            }
            if (spec.dbImage() != null && !spec.dbImage().isBlank()) {
                List<String> start = new ArrayList<>(List.of("run", "-d", "--name", db, "--network", network,
                        "--network-alias", "db", "--memory", "512m", "--tmpfs", "/var/lib/mysql", "--tmpfs", "/var/lib/postgresql/data"));
                spec.dbEnv().forEach((k, v) -> {
                    start.add("-e");
                    start.add(k + "=" + v);
                });
                start.add(spec.dbImage());
                var started = docker(120, start.toArray(String[]::new));
                if (!started.ok()) {
                    return new Outcome(false, -1, started.output(), "DB 컨테이너를 띄우지 못함");
                }
            }
            if (spec.prepare() != null && !spec.prepare().isBlank()) {
                // 준비 단계는 네트워크가 열려 있으므로 모델이 쓴 테스트는 그 뒤에 들여놓는다.
                Path late = spec.lateFile() == null ? null : workdir.resolve(spec.lateFile());
                Path held = null;
                if (late != null && java.nio.file.Files.exists(late)) {
                    held = java.nio.file.Files.createTempFile("hubrepro-late", ".java");
                    java.nio.file.Files.move(late, held, java.nio.file.StandardCopyOption.REPLACE_EXISTING);
                }
                var prepared = docker(spec.timeoutSeconds(), container(workdir, spec, cache, "bridge", id + "-prepare", spec.prepare()));
                if (held != null) {
                    java.nio.file.Files.createDirectories(late.getParent());
                    java.nio.file.Files.move(held, late, java.nio.file.StandardCopyOption.REPLACE_EXISTING);
                }
                if (!prepared.ok()) {
                    return new Outcome(false, prepared.exit(), prepared.output(), "준비 단계 실패 (빌드나 내려받기)");
                }
            }
            var tested = docker(spec.timeoutSeconds(), container(workdir, spec, cache, network, id + "-test", spec.test()));
            if (tested.timedOut()) {
                return new Outcome(false, -1, tested.output(), "시간 초과 " + spec.timeoutSeconds() + "초");
            }
            if (tested.exit() == 125) {
                // 125는 docker가 컨테이너를 시작하지 못했다는 뜻이다. 테스트가 실패한 것과 다르다.
                return new Outcome(false, 125, tested.output(), "컨테이너를 시작하지 못함 (이미지나 옵션 확인)");
            }
            return new Outcome(true, tested.exit(), tested.output(), "");
        } catch (java.io.IOException e) {
            return new Outcome(false, -1, "", "재현 테스트를 옮기지 못함: " + e.getMessage());
        } finally {
            docker(30, "rm", "-f", db, id + "-prepare", id + "-test");
            docker(30, "network", "rm", network);
        }
    }

    private static String[] container(Path workdir, Spec spec, String cache, String network, String name, String command) {
        List<String> args = new ArrayList<>(List.of("run", "--rm", "--name", name, "--network", network,
                "--memory", spec.memory(), "--cpus", "1", "--pids-limit", "512",
                "--cap-drop", "ALL", "--security-opt", "no-new-privileges",
                "-v", workdir.toAbsolutePath() + ":/work", "-w", "/work"));
        if (spec.cacheMount() != null && !spec.cacheMount().isBlank()) {
            args.addAll(List.of("-v", cache + ":" + spec.cacheMount()));
        }
        args.addAll(List.of(spec.image(), "sh", "-c", command));
        return args.toArray(String[]::new);
    }

    private record Result(int exit, String output, boolean timedOut) {
        boolean ok() {
            return exit == 0 && !timedOut;
        }
    }

    private static Result docker(int seconds, String... args) {
        List<String> command = new ArrayList<>();
        command.add("docker");
        command.addAll(List.of(args));
        try {
            Process process = new ProcessBuilder(command).redirectErrorStream(true).start();
            var output = new java.io.ByteArrayOutputStream();
            Thread reader = Thread.startVirtualThread(() -> {
                try (var in = process.getInputStream()) {
                    byte[] buffer = new byte[8192];
                    int n;
                    while ((n = in.read(buffer)) > 0) {
                        if (output.size() < OUTPUT_LIMIT * 2) {
                            output.write(buffer, 0, n);
                        }
                    }
                } catch (IOException ignored) {
                    // 프로세스가 끝나면 읽기도 끝난다.
                }
            });
            boolean done = process.waitFor(seconds, TimeUnit.SECONDS);
            if (!done) {
                process.destroyForcibly();
            }
            reader.join(2000);
            String text = output.toString(StandardCharsets.UTF_8);
            if (text.length() > OUTPUT_LIMIT) {
                text = text.substring(text.length() - OUTPUT_LIMIT);
            }
            return new Result(done ? process.exitValue() : -1, text, !done);
        } catch (IOException e) {
            return new Result(-1, "docker 실행 실패: " + e.getMessage(), false);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            return new Result(-1, "중단됨", false);
        }
    }
}
