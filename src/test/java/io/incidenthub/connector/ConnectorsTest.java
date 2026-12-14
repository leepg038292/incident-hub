package io.incidenthub.connector;

import io.incidenthub.config.HubProperties;
import org.junit.jupiter.api.Test;
import org.springframework.mock.env.MockEnvironment;

import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;

class ConnectorsTest {

    private final MockEnvironment env = new MockEnvironment();

    private static Connector connector(String id, String source, Duration timeout, java.util.function.Supplier<String> read) {
        return new Connector() {
            public String id() {
                return id;
            }

            public List<String> requiredSettings() {
                return List.of("url", "user");
            }

            public String source() {
                return source;
            }

            public Duration timeout() {
                return timeout;
            }

            public String onAlert(String service, Settings settings) {
                return read.get();
            }
        };
    }

    private Connectors connectors(Connector... all) {
        var target = new HubProperties.Target(null, null, true, Map.of());
        var properties = new HubProperties(null, null, Duration.ZERO, 1, null, null, null, Map.of("shop", target));
        return new Connectors(List.of(all), env, properties);
    }

    @Test
    void 설정으로_끄면_값이_있어도_돌지_않는다() {
        Connector a = connector("a", "db", Duration.ofSeconds(1), () -> "a");
        Connector b = connector("b", "db", Duration.ofSeconds(1), () -> "b");
        for (String id : List.of("a", "b")) {
            set(id, "url", "x");
            set(id, "user", "y");
        }
        env.setProperty("hub.services.shop.disabled", "a, other");
        var connectors = connectors(a, b);
        assertThat(connectors.state("shop", a)).isEqualTo(Connectors.State.끔);
        assertThat(connectors.onAlert("shop")).containsEntry("db", "b");
        env.setProperty("hub.disabled", "b");
        assertThat(connectors.state("shop", b)).isEqualTo(Connectors.State.끔);
    }

    @Test
    void 설정했는데_빌드에서_빠진_도구를_알려_준다() {
        set("kafka", "bootstrap-servers", "localhost:9092");
        assertThat(connectors().leftOut("shop")).containsExactly("kafka");
    }

    @Test
    void 묶음으로_적는_설정도_채운_것으로_본다() {
        Connector http = new Connector() {
            public String id() {
                return "http";
            }

            public List<String> requiredSettings() {
                return List.of("urls");
            }
        };
        var connectors = connectors(http);
        assertThat(connectors.state("shop", http)).isEqualTo(Connectors.State.꺼짐);
        set("http", "urls.status", "http://localhost");
        assertThat(connectors.state("shop", http)).isEqualTo(Connectors.State.켜짐);
    }

    private void set(String connector, String key, String value) {
        env.setProperty("hub.services.shop.connectors." + connector + "." + key, value);
    }

    @Test
    void 주소를_채운_것만_켜지고_일부만_채우면_부족으로_본다() {
        Connector a = connector("a", "db", Duration.ofSeconds(1), () -> "a");
        var connectors = connectors(a);
        assertThat(connectors.state("shop", a)).isEqualTo(Connectors.State.꺼짐);
        set("a", "url", "jdbc:x");
        assertThat(connectors.state("shop", a)).isEqualTo(Connectors.State.설정_부족);
        set("a", "user", "reader");
        assertThat(connectors.state("shop", a)).isEqualTo(Connectors.State.켜짐);
        set("a", "enabled", "false");
        assertThat(connectors.state("shop", a)).isEqualTo(Connectors.State.끔);
        assertThat(connectors.onAlert("shop")).isEmpty();
    }

    @Test
    void 하나가_멈추거나_실패해도_나머지_글은_남는다() {
        Connector stuck = connector("stuck", "thread", Duration.ofMillis(200), () -> {
            try {
                Thread.sleep(60_000);
            } catch (InterruptedException ignored) {
                // 그만 기다린다.
            }
            return "늦게 온 글";
        });
        Connector broken = connector("broken", "metric", Duration.ofSeconds(1), () -> {
            throw new IllegalStateException("x");
        });
        Connector fine = connector("fine", "db", Duration.ofSeconds(1), () -> "DB 글\n");
        for (String id : List.of("stuck", "broken", "fine")) {
            set(id, "url", "u");
            set(id, "user", "u");
        }
        Instant start = Instant.now();

        var found = connectors(stuck, broken, fine).onAlert("shop");

        assertThat(Duration.between(start, Instant.now())).isLessThan(Duration.ofSeconds(5));
        assertThat(found).containsExactly(
                Map.entry("thread", "[stuck] 확인 불가 (시간 초과)\n"),
                Map.entry("metric", "[broken] 확인 불가 (IllegalStateException)\n"),
                Map.entry("db", "DB 글\n"));
    }
}
