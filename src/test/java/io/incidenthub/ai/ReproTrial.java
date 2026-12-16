package io.incidenthub.ai;

import io.incidenthub.config.HubProperties;
import io.incidenthub.verify.Reproducer;
import io.incidenthub.verify.Sandbox;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable;
import tools.jackson.databind.json.JsonMapper;

import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.Map;

/**
 * 재현 검증을 진짜 모델과 진짜 Docker로 한 번 돌려 보는 수동 시험. 평소에는 건너뛴다.
 * 환경 변수: REPRO_REPO, REPRO_REF, REPRO_LOG(파일), REPRO_CLAIM(파일), REPRO_OUT(결과를 쓸 파일),
 * REPRO_IMAGE, REPRO_PREPARE, REPRO_TEST, REPRO_DB_IMAGE
 */
@EnabledIfEnvironmentVariable(named = "REPRO_REPO", matches = ".+")
class ReproTrial {

    @Test
    void 한_번_돌려_본다() throws Exception {
        var env = System.getenv();
        var properties = new HubProperties(null, null, Duration.ZERO, 1, null, null,
                new HubProperties.Ai("claude-cli", env.getOrDefault("REPRO_MODEL", "haiku"), "claude", Duration.ofSeconds(240),
                        false, 12, true, true), Map.of());
        var model = new ClaudeCli(properties, JsonMapper.builder().build());
        var config = new Reproducer.Config(env.get("REPRO_IMAGE"), env.get("REPRO_PREPARE"), env.get("REPRO_TEST"),
                env.get("REPRO_DB_IMAGE"), Map.of("MARIADB_ROOT_PASSWORD", "repro", "MARIADB_DATABASE", "repro"),
                "/root/.gradle", 900, "3g");
        Path source = Reproducer.export(env.get("REPRO_REPO"), env.getOrDefault("REPRO_REF", "HEAD"));
        String report;
        try {
            var result = new Reproducer(model, new Sandbox()::run).reproduce(source,
                    Files.readString(Path.of(env.get("REPRO_CLAIM"))), Files.readString(Path.of(env.get("REPRO_LOG"))), config);
            report = result.verdict() + " | " + result.reason();
        } finally {
            Reproducer.delete(source);
        }
        Files.writeString(Path.of(env.get("REPRO_OUT")), report + "\n");
    }
}
