package io.incidenthub;

import com.sun.net.httpserver.HttpServer;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.web.server.LocalServerPort;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

import javax.crypto.Mac;
import javax.crypto.spec.SecretKeySpec;
import java.io.IOException;
import java.net.InetSocketAddress;
import java.net.URI;
import java.net.URLEncoder;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.util.*;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.Executors;
import java.util.function.BooleanSupplier;

import static org.assertj.core.api.Assertions.assertThat;

// 서비스 설정은 공용 application.yml에 없다. 예시 파일(examples/waytoearth/hub.yml)을 그대로 읽어서, 예시가 깨지면 이 시험이 실패한다.
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT,
        properties = "spring.config.import=file:examples/waytoearth/hub.yml")
class IncidentFlowTest {

    // ---- 가짜 대상 서비스와 가짜 Slack ----
    static final HttpServer FAKE;
    static final Set<String> lost = Collections.synchronizedSet(new LinkedHashSet<>());
    static volatile boolean unknown;
    static final List<String> recovered = new CopyOnWriteArrayList<>();
    static final List<String> queries = new CopyOnWriteArrayList<>();
    static final List<String> slack = new CopyOnWriteArrayList<>();
    static final JsonMapper JSON = JsonMapper.builder().build();

    static {
        try {
            FAKE = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        } catch (IOException e) {
            throw new IllegalStateException(e);
        }
        FAKE.createContext("/", exchange -> {
            String path = exchange.getRequestURI().getPath();
            String body = new String(exchange.getRequestBody().readAllBytes(), StandardCharsets.UTF_8);
            String reply = "{}";
            if (path.equals("/ops/incidents/affected") || path.equals("/ops/incidents/verify")) {
                queries.add(exchange.getRequestURI().getRawQuery());
                if (unknown) {
                    reply = "{\"status\":\"UNKNOWN\",\"reason\":\"pending\"}";
                } else if (path.endsWith("affected")) {
                    reply = JSON.writeValueAsString(Map.of("status", "OK", "ids", List.copyOf(lost)));
                } else {
                    reply = "{\"status\":\"OK\",\"remaining\":" + lost.size() + "}";
                }
            } else if (path.equals("/ops/incidents/recover")) {
                recovered.add(body);
                JSON.readTree(body).path("ids").forEach(id -> lost.remove(id.asString()));
            } else if (path.startsWith("/slack/")) {
                slack.add(body);
                reply = "{\"ok\":true,\"ts\":\"1.1\"}";
            }
            byte[] bytes = reply.getBytes(StandardCharsets.UTF_8);
            exchange.getResponseHeaders().add("Content-Type", "application/json");
            exchange.sendResponseHeaders(200, bytes.length);
            exchange.getResponseBody().write(bytes);
            exchange.close();
        });
        FAKE.setExecutor(Executors.newCachedThreadPool());
        FAKE.start();
    }

    @DynamicPropertySource
    static void properties(DynamicPropertyRegistry registry) {
        String fake = "http://127.0.0.1:" + FAKE.getAddress().getPort();
        registry.add("spring.datasource.url", () -> "jdbc:h2:mem:flow;DB_CLOSE_DELAY=-1");
        registry.add("hub.alert-token", () -> "alert-test");
        registry.add("hub.admin-token", () -> "admin-test");
        registry.add("hub.worker-delay", () -> "50ms");
        registry.add("hub.board-delay", () -> "50ms");
        registry.add("hub.retry-delay", () -> "100ms");
        registry.add("hub.max-attempts", () -> "200");
        registry.add("hub.slack.base-url", () -> fake + "/slack");
        registry.add("hub.slack.bot-token", () -> "bot-test");
        registry.add("hub.slack.channel", () -> "C1");
        registry.add("hub.slack.signing-secret", () -> "sign-test");
        registry.add("hub.slack.approvers", () -> "UOK");
        registry.add("hub.sentry.client-secret", () -> "sentry-test");
        registry.add("hub.sentry.routes[0].project", () -> "waytoearth");
        registry.add("hub.sentry.routes[0].contains", () -> "CrewStatOutboxProcessor");
        registry.add("hub.sentry.routes[0].service", () -> "waytoearth");
        registry.add("hub.sentry.routes[0].type", () -> "LOST");
        registry.add("hub.sentry.routes[1].project", () -> "waytoearth");
        registry.add("hub.sentry.routes[1].service", () -> "waytoearth");
        registry.add("hub.sentry.routes[1].type", () -> "ERROR");
        registry.add("hub.services.waytoearth.base-url", () -> fake);
    }

    @AfterAll
    static void stop() {
        FAKE.stop(0);
    }

    @LocalServerPort
    int port;

    final HttpClient http = HttpClient.newHttpClient();

    @BeforeEach
    void reset() {
        lost.clear();
        recovered.clear();
        unknown = false;
    }

    // ---- 시나리오 ----

    @Test
    void 같은_알림이_동시에_10번_와도_장애는_1건() throws Exception {
        lost.add("1");
        var pool = Executors.newFixedThreadPool(10);
        List<java.util.concurrent.Callable<Long>> calls = Collections.nCopies(10, () -> alert("dup"));
        var results = pool.invokeAll(calls);
        Set<Long> ids = new HashSet<>();
        for (var r : results) {
            ids.add(r.get());
        }
        pool.shutdown();

        assertThat(ids).hasSize(1);
        long id = ids.iterator().next();
        assertThat(incident(id).path("occurrences").asInt()).isEqualTo(10);
    }

    @Test
    void 승인하면_복구하고_확인한_뒤_종료한다() throws Exception {
        lost.addAll(List.of("1", "2"));
        long id = alert("happy");
        await(() -> status(id).equals("AWAITING_APPROVAL"));
        assertThat(recovered).isEmpty(); // 승인 전에는 아무것도 바꾸지 않는다
        await(() -> slack.stream().anyMatch(m -> m.contains(id + ":1")));
        assertThat(queries.get(0)).contains("from=").contains("%2B"); // 시간대의 +가 인코딩돼야 한다

        assertThat(click("UNOBODY", id + ":1", "sign-test")).isEqualTo(200);
        assertThat(status(id)).isEqualTo("AWAITING_APPROVAL");
        assertThat(click("UOK", id + ":1", "wrong-secret")).isEqualTo(401);

        assertThat(click("UOK", id + ":1", "sign-test")).isEqualTo(200);
        click("UOK", id + ":1", "sign-test"); // 두 번 눌러도
        await(() -> status(id).equals("RESOLVED"));

        assertThat(recovered).hasSize(1); // 복구는 한 번
        assertThat(lost).isEmpty();
        String report = send("GET", "/api/incidents/" + id + "/report", "admin-test", null).body();
        assertThat(report).contains("복구 승인 (2건)").contains("남은 건 0").contains("승인 권한이 없는");

        assertThat(alert("happy")).isNotEqualTo(id); // 닫힌 뒤의 알림은 새 장애
    }

    @Test
    void 승인_뒤에_영향_건이_늘면_다시_승인받는다() throws Exception {
        lost.add("1");
        long id = alert("changed");
        await(() -> status(id).equals("AWAITING_APPROVAL"));
        lost.add("2");

        approve(id, 1);
        await(() -> status(id).equals("AWAITING_APPROVAL")
                && incident(id).path("snapshotVersion").asInt() == 2);

        assertThat(recovered).isEmpty();
        assertThat(approve(id, 1)).isEqualTo(409); // 옛 목록에 대한 승인은 거절
        assertThat(approve(id, 2)).isEqualTo(200);
        await(() -> status(id).equals("RESOLVED"));
    }

    @Test
    void 판정_불가는_0건으로_처리하지_않는다() throws Exception {
        unknown = true;
        long id = alert("unknown");
        await(() -> status(id).equals("ASSESSING"));
        assertThat(incident(id).path("affectedCount").isNull()).isTrue();

        // 내용이 같은 재시도는 Slack에 다시 보내지 않는다
        String mine = "*장애 #" + id + "*";
        await(() -> slack.stream().anyMatch(m -> m.contains(mine) && m.contains("ASSESSING")));
        Thread.sleep(300);
        long sent = slack.stream().filter(m -> m.contains(mine)).count();
        Thread.sleep(600);
        assertThat(slack.stream().filter(m -> m.contains(mine)).count()).isEqualTo(sent);

        lost.add("9");
        unknown = false;
        await(() -> status(id).equals("AWAITING_APPROVAL"));
    }

    @Test
    void 서명은_받은_본문_그대로_확인한다() throws Exception {
        lost.add("1");
        long id = alert("raw-body");
        await(() -> status(id).equals("AWAITING_APPROVAL"));
        // Slack은 *를 %2A로 보낸다. Java의 URLEncoder와 다른 인코딩이다.
        String payload = "{\"type\":\"block_actions\",\"message\":{\"text\":\"*bold*\"},\"user\":{\"id\":\"UOK\"},"
                + "\"actions\":[{\"action_id\":\"approve_recover\",\"value\":\"" + id + ":1\"}]}";
        String body = "payload=" + URLEncoder.encode(payload, StandardCharsets.UTF_8).replace("*", "%2A");

        assertThat(post(body, "sign-test")).isEqualTo(200);
        await(() -> status(id).equals("RESOLVED"));
    }

    @Test
    void Sentry_이슈는_설정대로_장애가_된다() throws Exception {
        lost.add("1");
        String stat = "{\"action\":\"created\",\"data\":{\"issue\":{\"id\":\"77\",\"title\":\"SQLGrammarException: no table\","
                + "\"culprit\":\"c.w.s.crew.CrewStatOutboxProcessor in recordFailure\",\"project\":{\"slug\":\"waytoearth\"}}}}";

        assertThat(sentry("issue", stat, "wrong")).isEqualTo(401);
        assertThat(sentry("issue", stat, "sentry-test")).isEqualTo(200);
        await(() -> slack.stream().anyMatch(m -> m.contains("waytoearth / LOST") && m.contains("SQLGrammarException")));

        String other = stat.replace("CrewStatOutboxProcessor", "FeedService").replace("\"77\"", "\"78\"")
                .replace("SQLGrammarException", "NullPointerException");
        assertThat(sentry("issue", other, "sentry-test")).isEqualTo(200);
        await(() -> slack.stream().anyMatch(m -> m.contains("waytoearth / ERROR") && m.contains("NEEDS_HUMAN")));
    }

    @Test
    void 토큰이_없으면_알림을_받지_않는다() throws Exception {
        assertThat(send("POST", "/alerts", "nope", "{}").statusCode()).isEqualTo(401);
    }

    // ---- 도우미 ----

    long alert(String key) throws Exception {
        String body = JSON.writeValueAsString(Map.of("service", "waytoearth", "type", "LOST", "dedupKey", key,
                "message", "failed for user a@b.com"));
        HttpResponse<String> r = send("POST", "/alerts", "alert-test", body);
        assertThat(r.statusCode()).isEqualTo(202);
        return JSON.readTree(r.body()).path("incidentId").asLong();
    }

    JsonNode incident(long id) {
        return JSON.readTree(send("GET", "/api/incidents/" + id, "admin-test", null).body());
    }

    String status(long id) {
        return incident(id).path("status").asString();
    }

    int approve(long id, int version) {
        return send("POST", "/api/incidents/" + id + "/approve?snapshotVersion=" + version, "admin-test", null)
                .statusCode();
    }

    int click(String user, String value, String secret) throws Exception {
        String payload = JSON.writeValueAsString(Map.of("type", "block_actions", "user", Map.of("id", user),
                "actions", List.of(Map.of("action_id", "approve_recover", "value", value))));
        return post("payload=" + URLEncoder.encode(payload, StandardCharsets.UTF_8), secret);
    }

    int post(String body, String secret) throws Exception {
        String timestamp = String.valueOf(Instant.now().getEpochSecond());
        Mac mac = Mac.getInstance("HmacSHA256");
        mac.init(new SecretKeySpec(secret.getBytes(StandardCharsets.UTF_8), "HmacSHA256"));
        String signature = "v0=" + HexFormat.of()
                .formatHex(mac.doFinal(("v0:" + timestamp + ":" + body).getBytes(StandardCharsets.UTF_8)));
        return http.send(HttpRequest.newBuilder(URI.create("http://127.0.0.1:" + port + "/slack/interactions"))
                .header("Content-Type", "application/x-www-form-urlencoded")
                .header("X-Slack-Request-Timestamp", timestamp)
                .header("X-Slack-Signature", signature)
                .POST(HttpRequest.BodyPublishers.ofString(body)).build(), HttpResponse.BodyHandlers.ofString())
                .statusCode();
    }

    int sentry(String resource, String body, String secret) throws Exception {
        Mac mac = Mac.getInstance("HmacSHA256");
        mac.init(new SecretKeySpec(secret.getBytes(StandardCharsets.UTF_8), "HmacSHA256"));
        return http.send(HttpRequest.newBuilder(URI.create("http://127.0.0.1:" + port + "/webhooks/sentry"))
                .header("Content-Type", "application/json")
                .header("Sentry-Hook-Resource", resource)
                .header("Sentry-Hook-Signature",
                        HexFormat.of().formatHex(mac.doFinal(body.getBytes(StandardCharsets.UTF_8))))
                .POST(HttpRequest.BodyPublishers.ofString(body)).build(), HttpResponse.BodyHandlers.ofString())
                .statusCode();
    }

    HttpResponse<String> send(String method, String path, String token, String body) {
        try {
            return http.send(HttpRequest.newBuilder(URI.create("http://127.0.0.1:" + port + path))
                    .header("Authorization", "Bearer " + token)
                    .header("Content-Type", "application/json")
                    .method(method, body == null ? HttpRequest.BodyPublishers.noBody()
                            : HttpRequest.BodyPublishers.ofString(body))
                    .build(), HttpResponse.BodyHandlers.ofString());
        } catch (IOException | InterruptedException e) {
            throw new IllegalStateException(e);
        }
    }

    static void await(BooleanSupplier condition) throws InterruptedException {
        for (int i = 0; i < 200; i++) {
            if (condition.getAsBoolean()) {
                return;
            }
            Thread.sleep(50);
        }
        throw new AssertionError("condition not met in 10s");
    }
}
