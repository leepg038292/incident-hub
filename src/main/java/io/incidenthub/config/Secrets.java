package io.incidenthub.config;

import org.apache.commons.logging.Log;
import org.springframework.boot.EnvironmentPostProcessor;
import org.springframework.boot.SpringApplication;
import org.springframework.boot.logging.DeferredLogFactory;
import org.springframework.core.Ordered;
import org.springframework.core.env.ConfigurableEnvironment;
import org.springframework.core.env.EnumerablePropertySource;
import org.springframework.core.env.MapPropertySource;
import org.springframework.core.env.PropertySource;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.TimeUnit;

/**
 * 설정 값이 비밀 저장소를 가리키면 시작할 때 실제 값으로 바꾼다. 환경 변수든 설정 파일이든 같게 동작한다.
 * <pre>
 * ssm:/경로               AWS SSM Parameter Store
 * secretsmanager:이름     AWS Secrets Manager
 * secret-file:/경로       파일 내용 (Docker·Kubernetes의 secret)
 * </pre>
 * AWS 키는 설정에 적지 않고 aws 명령의 기본 인증(역할, 프로필)을 쓴다. 읽지 못하면 빈 값이 되어 그 기능은 꺼진다.
 * 값이 바뀌면 hub를 다시 켜야 반영된다.
 */
public class Secrets implements EnvironmentPostProcessor, Ordered {

    private final Log log;

    public Secrets(DeferredLogFactory logs) {
        this.log = logs.getLog(Secrets.class);
    }

    @Override
    public void postProcessEnvironment(ConfigurableEnvironment environment, SpringApplication application) {
        Set<String> names = new LinkedHashSet<>();
        for (PropertySource<?> source : environment.getPropertySources()) {
            if (source instanceof EnumerablePropertySource<?> enumerable) {
                names.addAll(List.of(enumerable.getPropertyNames()));
            }
        }
        Map<String, Object> found = new HashMap<>();
        Map<String, String> read = new HashMap<>();
        for (String name : names) {
            String value;
            try {
                value = environment.getProperty(name);
            } catch (RuntimeException e) {
                continue;
            }
            if (value == null || !isReference(value)) {
                continue;
            }
            found.put(name, read.computeIfAbsent(value, reference -> {
                try {
                    return resolve(environment, reference);
                } catch (IOException e) {
                    // 값이나 명령 출력은 남기지 않는다.
                    log.warn("비밀 값을 읽지 못했습니다. 설정=" + name + " 위치=" + reference + " (" + e.getMessage() + ")");
                    return "";
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                    return "";
                }
            }));
        }
        if (!found.isEmpty()) {
            environment.getPropertySources().addFirst(new MapPropertySource("secrets", found));
        }
    }

    private static boolean isReference(String value) {
        return value.startsWith("ssm:") || value.startsWith("secretsmanager:") || value.startsWith("secret-file:");
    }

    private static String resolve(ConfigurableEnvironment environment, String reference)
            throws IOException, InterruptedException {
        String target = reference.substring(reference.indexOf(':') + 1);
        if (reference.startsWith("secret-file:")) {
            try {
                return Files.readString(Path.of(target)).strip();
            } catch (IOException e) {
                throw new IOException("파일 없음 또는 권한 없음");
            }
        }
        List<String> command = new ArrayList<>(List.of(environment.getProperty("hub.secrets.aws-command", "aws")));
        String region = environment.getProperty("hub.secrets.region", "");
        if (!region.isBlank()) {
            command.addAll(List.of("--region", region));
        }
        command.addAll(reference.startsWith("ssm:")
                ? List.of("ssm", "get-parameter", "--name=" + target, "--with-decryption", "--query", "Parameter.Value")
                : List.of("secretsmanager", "get-secret-value", "--secret-id=" + target, "--query", "SecretString"));
        command.addAll(List.of("--output", "text"));
        Path output = Files.createTempFile("secret", ".out");
        try {
            // 경고 글이 값에 섞이지 않도록 표준 에러는 버린다.
            Process process = new ProcessBuilder(command).redirectOutput(output.toFile())
                    .redirectError(ProcessBuilder.Redirect.DISCARD).start();
            try {
                if (!process.waitFor(10, TimeUnit.SECONDS)) {
                    throw new IOException("시간 초과");
                }
            } finally {
                process.destroyForcibly();
            }
            if (process.exitValue() != 0) {
                throw new IOException("aws 명령 종료코드 " + process.exitValue());
            }
            return Files.readString(output).strip();
        } finally {
            Files.deleteIfExists(output);
        }
    }

    @Override
    public int getOrder() {
        // 설정 파일을 읽은 뒤에 돈다.
        return Ordered.LOWEST_PRECEDENCE;
    }
}
