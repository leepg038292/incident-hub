package io.incidenthub.analysis;

import io.incidenthub.connector.Settings;
import org.springframework.core.annotation.Order;
import org.springframework.stereotype.Component;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;

@Component
@Order(26)
class RabbitMqConnector extends Probe {

    @Override
    public String id() {
        return "rabbitmq";
    }

    @Override
    public List<String> requiredSettings() {
        return List.of("url");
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
        return "RabbitMQ 상태";
    }

    @Override
    String read(Settings settings) {
        String body = Http.authorized(settings.get("user"), settings.get("password"), "").get()
                .uri(settings.get("url").replaceAll("/$", "") + "/api/queues").retrieve().body(String.class);
        List<JsonNode> queues = new ArrayList<>();
        JsonMapper.shared().readTree(body).forEach(queues::add);
        // 많이 쌓인 큐부터 보여준다.
        queues.sort(Comparator.comparingLong((JsonNode q) -> q.path("messages").asLong(0)).reversed());
        StringBuilder out = new StringBuilder("큐 ").append(queues.size()).append("개\n");
        queues.stream().limit(10).forEach(q -> out.append(q.path("name").asString("")).append(": 쌓인 메시지 ")
                .append(q.path("messages").asLong(0)).append(", 소비자 ").append(q.path("consumers").asLong(0)).append('\n'));
        return out.toString();
    }
}
