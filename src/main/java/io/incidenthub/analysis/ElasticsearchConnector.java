package io.incidenthub.analysis;

import io.incidenthub.connector.Settings;
import org.springframework.core.annotation.Order;
import org.springframework.stereotype.Component;

import java.util.List;
import java.util.Objects;

@Component
@Order(25)
class ElasticsearchConnector extends Probe {

    @Override
    public String id() {
        return "elasticsearch";
    }

    @Override
    public List<String> requiredSettings() {
        return List.of("url");
    }

    @Override
    public String source() {
        return "search";
    }

    @Override
    public String category() {
        return "검색";
    }

    @Override
    String title() {
        return "Elasticsearch 상태";
    }

    @Override
    String read(Settings settings) {
        String base = settings.get("url").replaceAll("/$", "");
        var client = settings.get("api-key").isBlank() ? Http.authorized(settings)
                : Http.client().mutate().defaultHeader("Authorization", "ApiKey " + settings.get("api-key")).build();
        return "cluster: " + cut(client.get().uri(base + "/_cluster/health").retrieve().body(String.class), 600) + "\n"
                + "nodes:\n" + client.get().uri(base + "/_cat/nodes?v&h=name,heap.percent,ram.percent,cpu").retrieve().body(String.class)
                + "red 인덱스:\n" + Objects.requireNonNullElse(
                        client.get().uri(base + "/_cat/indices?health=red&h=index,health").retrieve().body(String.class), "없음\n");
    }
}
