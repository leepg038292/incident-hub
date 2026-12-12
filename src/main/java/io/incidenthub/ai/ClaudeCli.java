package io.incidenthub.ai;

import io.incidenthub.config.HubProperties;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.stereotype.Component;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Comparator;
import java.util.List;
import java.util.Map;
import java.util.concurrent.TimeUnit;
import java.util.stream.Stream;

/**
 * 이 컴퓨터에 로그인된 Claude Code를 `claude -p`로 부른다. API 키 없이 구독 한도를 쓴다.
 * 혼자 돌려 보는 용도다. 서버에 올리거나 여럿이 쓸 때는 API 구현으로 바꾼다.
 * <p>
 * 입력은 믿을 수 없는 글이므로 도구와 사용자 설정을 모두 끄고, 빈 폴더에서,
 * hub의 비밀 값이 없는 환경 변수로 실행한다.
 */
@Component
@ConditionalOnProperty(name = "hub.ai.provider", havingValue = "claude-cli")
class ClaudeCli implements Model {

    private static final List<String> PASSED_ENV =
            List.of("HOME", "PATH", "USER", "LOGNAME", "TMPDIR", "LANG", "LC_ALL");

    private final HubProperties.Ai ai;
    private final JsonMapper jsonMapper;

    ClaudeCli(HubProperties properties, JsonMapper jsonMapper) {
        this.ai = properties.ai();
        this.jsonMapper = jsonMapper;
    }

    @Override
    public Reply ask(String system, String input, String schema) {
        try {
            Path dir = Files.createTempDirectory("hub-ai");
            try {
                return run(system, input, schema, dir);
            } finally {
                delete(dir);
            }
        } catch (IOException e) {
            throw new IllegalStateException("claude 실행 실패", e);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new IllegalStateException("claude 실행이 중단됨", e);
        }
    }

    private Reply run(String system, String input, String schema, Path dir) throws IOException, InterruptedException {
        Path in = Files.writeString(dir.resolve("in.txt"), input);
        Path out = dir.resolve("out.json");
        Path work = Files.createDirectory(dir.resolve("work"));
        ProcessBuilder builder = new ProcessBuilder(ai.command(), "-p",
                "--model", ai.model(),
                "--safe-mode", "--tools", "", "--strict-mcp-config", "--setting-sources", "",
                "--disable-slash-commands", "--no-session-persistence",
                "--output-format", "json", "--system-prompt", system, "--json-schema", schema)
                .directory(work.toFile())
                .redirectInput(in.toFile())
                .redirectOutput(out.toFile())
                .redirectError(ProcessBuilder.Redirect.DISCARD);
        Map<String, String> env = builder.environment();
        env.keySet().retainAll(PASSED_ENV);

        Process process = builder.start();
        if (!process.waitFor(ai.timeout().toMillis(), TimeUnit.MILLISECONDS)) {
            process.destroyForcibly();
            throw new IllegalStateException("claude 응답 시간 초과");
        }
        JsonNode result = jsonMapper.readTree(Files.readString(out));
        JsonNode body = result.path("structured_output");
        if (process.exitValue() != 0 || result.path("is_error").asBoolean(false) || !body.isObject()) {
            throw new IllegalStateException("claude 실패: exit=" + process.exitValue() + " "
                    + result.path("subtype").asString(""));
        }
        JsonNode usage = result.path("usage");
        return new Reply(body,
                usage.path("input_tokens").asLong(0) + usage.path("cache_creation_input_tokens").asLong(0)
                        + usage.path("cache_read_input_tokens").asLong(0),
                usage.path("output_tokens").asLong(0));
    }

    private static void delete(Path dir) {
        try (Stream<Path> files = Files.walk(dir)) {
            files.sorted(Comparator.reverseOrder()).forEach(file -> file.toFile().delete());
        } catch (IOException ignored) {
            // 임시 폴더는 남아도 된다.
        }
    }
}
