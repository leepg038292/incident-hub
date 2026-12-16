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

    private static Reproducer.Result result(java.util.List<Reproducer.Result> runs) {
        return runs.getLast();
    }

    @Test
    void 한_번_돌려_본다() throws Exception {
        var env = System.getenv();
        var properties = new HubProperties(null, null, Duration.ZERO, 1, null, null,
                new HubProperties.Ai("claude-cli", env.getOrDefault("REPRO_MODEL", "haiku"), "claude", Duration.ofSeconds(240),
                        false, 12, true, true), Map.of());
        var model = new ClaudeCli(properties, JsonMapper.builder().build());
        String extra = env.getOrDefault("REPRO_EXTRA", "");
        String hint = env.get("REPRO_HINT") == null ? "" : Files.readString(Path.of(env.get("REPRO_HINT")));
        int repeat = Integer.parseInt(env.getOrDefault("REPRO_REPEAT", "3"));
        var config = new Reproducer.Config(env.get("REPRO_IMAGE"), env.get("REPRO_PREPARE"), env.get("REPRO_TEST"),
                env.get("REPRO_DB_IMAGE"), Map.of("MARIADB_ROOT_PASSWORD", "repro", "MARIADB_DATABASE", "repro"),
                "/root/.gradle", 900, "3g", extra.isBlank() ? java.util.List.of() : java.util.List.of(extra.split(",")), hint, repeat);
        var runs = new java.util.ArrayList<Reproducer.Result>();
        for (int n = 1; n <= repeat; n++) {
            Path source = Reproducer.export(env.get("REPRO_REPO"), env.getOrDefault("REPRO_REF", "HEAD"));
            java.util.Set<Path> before = new java.util.HashSet<>();
            try (var walk = Files.walk(source.resolve("src/test"))) {
                walk.forEach(before::add);
            } catch (java.io.IOException e) {
                // src/test가 없는 저장소
            }
            try {
                var result = new Reproducer(model, new Sandbox()::run).reproduce(source,
                        Files.readString(Path.of(env.get("REPRO_CLAIM"))), Files.readString(Path.of(env.get("REPRO_LOG"))), config);
                runs.add(result);
                // 모델이 쓴 테스트를 사람이 읽을 수 있게 결과 옆에 남긴다.
                try (var walk = Files.walk(source.resolve("src/test"))) {
                    for (Path file : walk.filter(Files::isRegularFile).filter(f -> !before.contains(f)).toList()) {
                        Files.copy(file, Path.of(env.get("REPRO_OUT") + ".run" + n + "." + file.getFileName()),
                                java.nio.file.StandardCopyOption.REPLACE_EXISTING);
                    }
                }
            } finally {
                Reproducer.delete(source);
            }
            if (result(runs).verdict() != Reproducer.Verdict.재현됨) {
                break;
            }
        }
        var combined = Reproducer.combine(runs);
        StringBuilder detail = new StringBuilder();
        for (int n = 0; n < runs.size(); n++) {
            detail.append("\n  ").append(n + 1).append("회: ").append(runs.get(n).verdict()).append(" | ").append(runs.get(n).reason());
        }
        String report = combined.verdict() + " | " + combined.reason() + detail;
        Files.writeString(Path.of(env.get("REPRO_OUT")), report + "\n");
    }
}
