package io.incidenthub.analysis;

import io.incidenthub.connector.Connector;
import io.incidenthub.connector.Settings;
import org.slf4j.LoggerFactory;
import org.springframework.core.annotation.Order;
import org.springframework.stereotype.Component;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.concurrent.TimeUnit;
import java.util.regex.Pattern;

/**
 * 컨테이너가 살아 있는지, 다시 켜졌는지, 메모리를 얼마나 쓰는지와 최근 에러 로그. 이 컴퓨터의 docker 명령으로 읽기만 한다.
 * 다른 프로젝트의 컨테이너를 읽지 않도록 이름을 적은 것만 본다.
 * 설정: containers (쉼표로 구분), command (기본 docker)
 */
@Component
@Order(7)
class DockerConnector implements Connector {

    private static final Pattern ERROR_LINE = Pattern.compile("(?i)error|warn|fatal|exception|oom|killed|refused|denied");
    /** 명령에는 한글을 넣지 않는다. 컴퓨터의 언어 설정에 따라 인자가 깨진다. 값만 '|'로 받아 여기서 이름을 붙인다. */
    private static final String STATE = "{{.State.Status}}|{{.RestartCount}}|{{.State.OOMKilled}}|{{.State.ExitCode}}"
            + "|{{.State.StartedAt}}|{{if .State.Health}}{{.State.Health.Status}}{{end}}";

    static String state(String values) {
        String[] v = values.split("\\|", -1);
        if (v.length < 6) {
            return "상태 확인 불가";
        }
        return "상태=" + v[0] + " 재시작=" + v[1] + "회 메모리부족종료=" + v[2] + " 종료코드=" + v[3] + " 시작=" + v[4]
                + (v[5].isEmpty() ? "" : " 헬스체크=" + v[5]);
    }

    @Override
    public String id() {
        return "docker";
    }

    @Override
    public List<String> requiredSettings() {
        return List.of("containers");
    }

    @Override
    public String source() {
        return "container";
    }

    @Override
    public Duration timeout() {
        return Duration.ofSeconds(20);
    }

    @Override
    public String onAlert(String service, Settings settings) {
        String command = settings.get("command").isBlank() ? "docker" : settings.get("command");
        StringBuilder out = new StringBuilder("[컨테이너 상태: 알림 직후 한 번 조회]\n");
        Arrays.stream(settings.get("containers").split(",")).map(String::strip).filter(n -> !n.isEmpty())
                .forEach(name -> out.append(describe(command, name)));
        return out.toString();
    }

    private String describe(String command, String name) {
        // '-'로 시작하는 이름은 docker의 옵션으로 읽힌다.
        if (name.startsWith("-")) {
            return name + ": 확인 불가 (이름이 올바르지 않음)\n";
        }
        try {
            String state = state(run(command, "inspect", "--format", STATE, name).getFirst());
            StringBuilder out = new StringBuilder(name).append(": ").append(state).append('\n');
            if (state.startsWith("상태=running")) {
                run(command, "stats", "--no-stream", "--format", "{{.CPUPerc}}|{{.MemUsage}}|{{.MemPerc}}", name)
                        .forEach(line -> {
                            String[] v = line.split("\\|", -1);
                            if (v.length == 3) {
                                out.append(name).append(" 사용량: CPU=").append(v[0]).append(" 메모리=").append(v[1])
                                        .append("(").append(v[2]).append(")\n");
                            }
                        });
            }
            List<String> errors = run(command, "logs", "--since", "15m", "--tail", "500", name).stream()
                    .filter(line -> ERROR_LINE.matcher(line).find()).toList();
            errors.subList(Math.max(0, errors.size() - 8), errors.size()).forEach(line ->
                    out.append(name).append(" 로그: ").append(line.length() > 200 ? line.substring(0, 200) : line).append('\n'));
            if (errors.isEmpty()) {
                out.append(name).append(" 로그: 최근 15분(마지막 500줄)에 에러·경고 줄 없음\n");
            }
            return out.toString();
        } catch (IOException e) {
            LoggerFactory.getLogger(DockerConnector.class).warn("컨테이너를 읽지 못했습니다. name={} {}", name, e.getMessage());
            return name + ": 확인 불가 (docker 명령 실패)\n";
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            return name + ": 확인 불가 (중단됨)\n";
        }
    }

    private static List<String> run(String... command) throws IOException, InterruptedException {
        // 출력이 길어도 멈추지 않도록 파일로 받는다. 컨테이너 로그는 표준 에러로도 나온다.
        Path output = Files.createTempFile("docker", ".out");
        try {
            Process process = new ProcessBuilder(command).redirectErrorStream(true).redirectOutput(output.toFile()).start();
            try {
                if (!process.waitFor(5, TimeUnit.SECONDS)) {
                    throw new IOException("시간 초과");
                }
            } finally {
                process.destroyForcibly();
            }
            List<String> lines = new ArrayList<>(new String(Files.readAllBytes(output), StandardCharsets.UTF_8).lines().toList());
            if (process.exitValue() != 0) {
                throw new IOException(lines.isEmpty() ? "종료코드 " + process.exitValue() : lines.getFirst());
            }
            return lines;
        } finally {
            Files.deleteIfExists(output);
        }
    }
}
