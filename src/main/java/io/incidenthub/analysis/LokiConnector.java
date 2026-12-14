package io.incidenthub.analysis;

import io.incidenthub.connector.Settings;
import org.springframework.core.annotation.Order;
import org.springframework.stereotype.Component;
import tools.jackson.databind.json.JsonMapper;
import java.time.Instant;
import java.util.ArrayList;
import java.util.stream.Collectors;
import java.util.List;

@Component
@Order(28)
class LokiConnector extends Probe {

    @Override
    public String id() {
        return "loki";
    }

    @Override
    public List<String> requiredSettings() {
        return List.of("url", "query");
    }

    @Override
    public String source() {
        return "remotelog";
    }

    @Override
    public String category() {
        return "로그";
    }

    @Override
    String title() {
        return "Loki 로그";
    }

    @Override
    String read(Settings settings) {
        Instant now = Instant.now();
        String body = Http.authorized(settings).get()
                .uri(settings.get("url").replaceAll("/$", "") + "/loki/api/v1/query_range?query={q}&start={s}&end={e}&limit=40&direction=backward",
                        settings.get("query"), now.minusSeconds(900).getEpochSecond(), now.getEpochSecond())
                .headers(h -> {
                    if (!settings.get("tenant").isBlank()) {
                        h.set("X-Scope-OrgID", settings.get("tenant"));
                    }
                })
                .retrieve().body(String.class);
        List<String> lines = new ArrayList<>();
        JsonMapper.shared().readTree(body).path("data").path("result")
                .forEach(stream -> stream.path("values").forEach(v -> lines.add(v.get(0).asString("") + " " + cut(v.get(1).asString(""), 200))));
        lines.sort(null);
        return lines.isEmpty() ? "최근 15분에 맞는 로그 없음\n"
                : lines.stream().map(l -> l.substring(l.indexOf(' ') + 1)).collect(Collectors.joining("\n")) + "\n";
    }
}
