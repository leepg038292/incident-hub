package io.incidenthub.target;

import io.incidenthub.config.HubProperties;
import org.springframework.http.HttpHeaders;
import org.springframework.http.client.SimpleClientHttpRequestFactory;
import org.springframework.stereotype.Component;
import org.springframework.web.client.RestClient;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

import java.time.Duration;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/** 대상 서비스 호출. 규약은 docs/service-api.md. 어떤 실패든 "0건"으로 바꾸지 않는다. */
@Component
public class TargetClient {

    private final JsonMapper jsonMapper;
    private final RestClient restClient;

    public TargetClient(JsonMapper jsonMapper) {
        this.jsonMapper = jsonMapper;
        SimpleClientHttpRequestFactory factory = new SimpleClientHttpRequestFactory();
        factory.setConnectTimeout(Duration.ofSeconds(3));
        factory.setReadTimeout(Duration.ofSeconds(10));
        this.restClient = RestClient.builder().requestFactory(factory).build();
    }

    /** ok가 false면 판정 불가이고 reason에 이유가 있다. */
    public record Affected(boolean ok, String reason, List<String> ids) {
    }

    public record Verify(boolean ok, String reason, int remaining) {
    }

    public Affected affected(HubProperties.Target target, String type, Map<String, String> conditions) {
        try {
            JsonNode body = get(target, "/ops/incidents/affected", type, conditions);
            if (!"OK".equals(body.path("status").asString(""))) {
                return new Affected(false, reason(body), List.of());
            }
            if (!body.path("ids").isArray()) {
                return new Affected(false, "응답에 ids가 없음", List.of());
            }
            List<String> ids = new ArrayList<>();
            body.path("ids").forEach(id -> ids.add(id.asString()));
            return new Affected(true, null, ids.stream().sorted().distinct().toList());
        } catch (RuntimeException e) {
            return new Affected(false, "조회 실패: " + e.getClass().getSimpleName(), List.of());
        }
    }

    public Verify verify(HubProperties.Target target, String type, Map<String, String> conditions) {
        try {
            JsonNode body = get(target, "/ops/incidents/verify", type, conditions);
            if (!"OK".equals(body.path("status").asString("")) || !body.path("remaining").isNumber()) {
                return new Verify(false, reason(body), 0);
            }
            return new Verify(true, null, body.path("remaining").asInt());
        } catch (RuntimeException e) {
            return new Verify(false, "확인 실패: " + e.getClass().getSimpleName(), 0);
        }
    }

    /** 실패하면 예외를 던진다. 호출자는 실패로 단정하지 않고 verify로 확인한다. */
    public void recover(HubProperties.Target target, String type, Map<String, String> conditions,
                        List<String> ids, String requestId) {
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("type", type);
        body.put("conditions", conditions);
        body.put("ids", ids);
        body.put("dryRun", false);
        body.put("requestId", requestId);
        restClient.post()
                .uri(target.baseUrl() + "/ops/incidents/recover")
                .headers(headers -> authorize(headers, target))
                .header(HttpHeaders.CONTENT_TYPE, "application/json")
                .body(jsonMapper.writeValueAsString(body))
                .retrieve()
                .toBodilessEntity();
    }

    private JsonNode get(HubProperties.Target target, String path, String type, Map<String, String> conditions) {
        StringBuilder url = new StringBuilder(target.baseUrl()).append(path).append("?type={type}");
        List<Object> values = new ArrayList<>();
        values.add(type);
        conditions.forEach((name, value) -> {
            url.append('&').append(name).append("={v").append(values.size()).append('}');
            values.add(value);
        });
        String response = restClient.get()
                .uri(url.toString(), values.toArray())
                .headers(headers -> authorize(headers, target))
                .retrieve()
                .body(String.class);
        return jsonMapper.readTree(response);
    }

    private void authorize(HttpHeaders headers, HubProperties.Target target) {
        if (target.token() != null && !target.token().isBlank()) {
            headers.setBearerAuth(target.token());
        }
    }

    private String reason(JsonNode body) {
        return body.path("reason").asString("판정 불가");
    }
}
