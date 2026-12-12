package io.incidenthub;

import io.incidenthub.alert.AlertRequest;
import io.incidenthub.incident.Incident;
import io.incidenthub.incident.IncidentService;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Instant;
import java.util.function.BooleanSupplier;

import static org.assertj.core.api.Assertions.assertThat;

/** claude 대신 가짜 스크립트를 실행해 인자, 환경 변수, 실패 처리를 확인한다. */
@SpringBootTest
class AiSummaryTest {

    static final Path DIR;
    static final Path SCRIPT;

    static {
        try {
            DIR = Files.createTempDirectory("fake-claude");
            SCRIPT = Files.writeString(DIR.resolve("claude"), """
                    #!/bin/sh
                    input=$(cat)
                    printf '%s\\n' "$@" > DIR/args.txt
                    env > DIR/env.txt
                    case "$input" in
                      *boom*) echo 'not json'; exit 1 ;;
                    esac
                    echo '{"is_error":false,"structured_output":{"summary":"통계 반영 실패","causes":["권한 없음 token=abc123","두 번째\\\\n줄"]}}'
                    """.replace("DIR", DIR.toString()));
            SCRIPT.toFile().setExecutable(true);
        } catch (IOException e) {
            throw new IllegalStateException(e);
        }
    }

    @DynamicPropertySource
    static void properties(DynamicPropertyRegistry registry) {
        registry.add("spring.datasource.url", () -> "jdbc:h2:mem:ai;DB_CLOSE_DELAY=-1");
        registry.add("hub.ai.provider", () -> "claude-cli");
        registry.add("hub.ai.command", SCRIPT::toString);
        registry.add("hub.ai.poll-delay", () -> "50ms");
    }

    @Autowired
    IncidentService incidents;

    @Test
    void 요약과_원인_후보를_저장하고_도구_없이_실행한다() throws IOException {
        long id = alert("ok", "ArithmeticException");

        await(() -> get(id).getAiSummary() != null);
        assertThat(get(id).getAiSummary()).isEqualTo("통계 반영 실패");
        assertThat(get(id).getAiCauses().split("\n")).hasSize(2);
        assertThat(get(id).getAiCauses()).doesNotContain("abc123");
        assertThat(Files.readString(DIR.resolve("args.txt"))).contains("--tools\n\n", "--safe-mode", "--strict-mcp-config");
        assertThat(Files.readString(DIR.resolve("env.txt"))).doesNotContain("SLACK_", "HUB_", "ANTHROPIC_");
    }

    @Test
    void 호출이_실패하면_AI_칸만_비운다() {
        long id = alert("fail", "boom");

        await(() -> !incidents.unanalyzed().contains(id) && get(id).getStatus().name().equals("NEEDS_HUMAN"));
        assertThat(get(id).getAiSummary()).isNull();
    }

    private long alert(String key, String message) {
        return incidents.receive(new AlertRequest("none", "LOST", key, Instant.now(), message, null));
    }

    private Incident get(long id) {
        return incidents.find(id).orElseThrow();
    }

    private static void await(BooleanSupplier done) {
        long end = System.currentTimeMillis() + 10_000;
        while (!done.getAsBoolean()) {
            assertThat(System.currentTimeMillis()).isLessThan(end);
            try {
                Thread.sleep(50);
            } catch (InterruptedException e) {
                throw new IllegalStateException(e);
            }
        }
    }
}
