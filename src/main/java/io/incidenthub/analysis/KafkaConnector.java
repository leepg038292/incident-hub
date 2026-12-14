package io.incidenthub.analysis;

import io.incidenthub.connector.Settings;
import org.springframework.boot.autoconfigure.condition.ConditionalOnClass;
import org.springframework.core.annotation.Order;
import org.springframework.stereotype.Component;
import org.apache.kafka.clients.admin.Admin;
import org.apache.kafka.clients.admin.AdminClientConfig;
import org.apache.kafka.clients.admin.OffsetSpec;
import org.apache.kafka.common.TopicPartition;
import java.time.Duration;
import java.util.HashMap;
import java.util.Map;
import java.util.Properties;
import java.util.concurrent.TimeUnit;
import java.util.List;

@Component
// 빌드에서 라이브러리를 빼면 등록하지 않는다.
@ConditionalOnClass(name = "org.apache.kafka.clients.admin.Admin")
@Order(27)
class KafkaConnector extends Probe {

    @Override
    public String id() {
        return "kafka";
    }

    @Override
    public List<String> requiredSettings() {
        return List.of("bootstrap-servers");
    }

    @Override
    public String source() {
        return "queue";
    }

    @Override
    public String category() {
        return "메시지 큐";
    }

    @Override
    String title() {
        return "Kafka 상태";
    }

    @Override
    public Duration timeout() {
        return Duration.ofSeconds(20);
    }

    /** security-protocol(SASL_SSL 등), sasl-mechanism, user, password, truststore, truststore-password */
    static void secure(Properties config, Settings settings) {
        put(config, "security.protocol", settings.get("security-protocol"));
        put(config, "ssl.truststore.location", settings.get("truststore"));
        put(config, "ssl.truststore.password", settings.get("truststore-password"));
        if (!settings.get("user").isBlank()) {
            String mechanism = orDefault(settings, "sasl-mechanism", "PLAIN");
            String module = mechanism.startsWith("SCRAM") ? "org.apache.kafka.common.security.scram.ScramLoginModule"
                    : "org.apache.kafka.common.security.plain.PlainLoginModule";
            config.put("sasl.mechanism", mechanism);
            config.put("sasl.jaas.config", module + " required username=" + quote(settings.get("user"))
                    + " password=" + quote(settings.get("password")) + ";");
        }
    }

    private static String quote(String value) {
        return '"' + value.replace("\\", "\\\\").replace("\"", "\\\"") + '"';
    }

    private static void put(Properties config, String key, String value) {
        if (!value.isBlank()) {
            config.put(key, value);
        }
    }

    @Override
    String read(Settings settings) throws Exception {
        Properties config = new Properties();
        config.put(AdminClientConfig.BOOTSTRAP_SERVERS_CONFIG, settings.get("bootstrap-servers"));
        config.put(AdminClientConfig.REQUEST_TIMEOUT_MS_CONFIG, "3000");
        config.put(AdminClientConfig.DEFAULT_API_TIMEOUT_MS_CONFIG, "5000");
        secure(config, settings);
        StringBuilder out = new StringBuilder();
        try (Admin admin = Admin.create(config)) {
            out.append("브로커 ").append(admin.describeCluster().nodes().get(5, TimeUnit.SECONDS).size()).append("대\n");
            var groups = admin.listConsumerGroups().all().get(5, TimeUnit.SECONDS);
            for (var group : groups.stream().limit(10).toList()) {
                var committed = admin.listConsumerGroupOffsets(group.groupId()).partitionsToOffsetAndMetadata().get(5, TimeUnit.SECONDS);
                Map<TopicPartition, OffsetSpec> latest = new HashMap<>();
                committed.keySet().forEach(partition -> latest.put(partition, OffsetSpec.latest()));
                var ends = admin.listOffsets(latest).all().get(5, TimeUnit.SECONDS);
                long lag = committed.entrySet().stream().filter(e -> e.getValue() != null)
                        .mapToLong(e -> ends.get(e.getKey()).offset() - e.getValue().offset()).sum();
                out.append("소비자 그룹 ").append(group.groupId()).append(": 밀린 메시지 ").append(lag).append('\n');
            }
            if (groups.isEmpty()) {
                out.append("소비자 그룹 없음\n");
            }
        }
        return out.toString();
    }
}
