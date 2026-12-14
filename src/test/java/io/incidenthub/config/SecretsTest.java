package io.incidenthub.config;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.boot.SpringApplication;
import org.springframework.boot.context.properties.bind.Binder;
import org.springframework.boot.logging.DeferredLogs;
import org.springframework.core.env.MapPropertySource;
import org.springframework.core.env.StandardEnvironment;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;

class SecretsTest {

    @TempDir
    Path dir;

    @Test
    void 파일과_AWS를_가리키는_값을_실제_값으로_바꾸고_실패하면_비운다() throws IOException {
        Path file = Files.writeString(dir.resolve("pw"), "from-file\n");
        Path aws = Files.writeString(dir.resolve("aws"), "#!/bin/sh\necho warning >&2\ncase \"$*\" in *missing*) exit 1;; esac\necho from-aws\n");
        aws.toFile().setExecutable(true);
        var env = new StandardEnvironment();
        env.getPropertySources().addFirst(new MapPropertySource("test", Map.of(
                "hub.secrets.aws-command", aws.toString(),
                "DB_PW", "ssm:/shop/db",
                "a.password", "${DB_PW}",
                "a.file", "secret-file:" + file,
                "a.sm", "secretsmanager:shop/token",
                "a.gone", "ssm:/missing",
                "a.plain", "그대로")));

        new Secrets(new DeferredLogs()::getLog).postProcessEnvironment(env, new SpringApplication());

        var binder = Binder.get(env);
        assertThat(binder.bind("a.password", String.class).get()).isEqualTo("from-aws");
        assertThat(env.getProperty("a.file")).isEqualTo("from-file");
        assertThat(env.getProperty("a.sm")).isEqualTo("from-aws");
        assertThat(env.getProperty("a.gone")).isEmpty();
        assertThat(env.getProperty("a.plain")).isEqualTo("그대로");
    }
}
