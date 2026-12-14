package io.incidenthub.analysis;

import io.incidenthub.connector.Settings;
import org.springframework.core.annotation.Order;
import org.springframework.stereotype.Component;
import tools.jackson.databind.json.JsonMapper;
import java.time.Duration;
import java.util.List;

@Component
@Order(35)
class DatadogConnector extends Probe {

    @Override
    public String id() {
        return "datadog";
    }

    @Override
    public List<String> requiredSettings() {
        return List.of("api-key", "app-key");
    }

    @Override
    public String source() {
        return "cloud";
    }

    @Override
    public String category() {
        return "클라우드";
    }

    @Override
    String title() {
        return "Datadog 경보와 에러 로그";
    }

    @Override
    public Duration timeout() {
        return Duration.ofSeconds(15);
    }

    @Override
    String read(Settings settings) {
        String base = orDefault(settings, "url", "https://api.datadoghq.com");
        var client = Http.client().mutate().defaultHeader("DD-API-KEY", settings.get("api-key"))
                .defaultHeader("DD-APPLICATION-KEY", settings.get("app-key")).build();
        StringBuilder out = new StringBuilder("울리고 있는 모니터:\n");
        var monitors = JsonMapper.shared().readTree(client.get()
                .uri(base + "/api/v1/monitor?group_states=alert,warn&page_size=100&page=0").retrieve().body(String.class));
        int count = 0;
        for (var monitor : monitors) {
            String state = monitor.path("overall_state").asString("");
            if ((state.equals("Alert") || state.equals("Warn")) && count++ < 10) {
                out.append(state).append(' ').append(cut(monitor.path("name").asString(""), 150)).append('\n');
            }
        }
        out.append(count == 0 ? "없음\n" : "").append("최근 15분 에러 로그:\n");
        var logs = JsonMapper.shared().readTree(client.get()
                .uri(base + "/api/v2/logs/events?filter[query]={q}&filter[from]=now-15m&page[limit]=30&sort=-timestamp",
                        orDefault(settings, "query", "status:error"))
                .retrieve().body(String.class)).path("data");
        logs.forEach(l -> out.append(cut(l.path("attributes").path("message").asString(""), 200)).append('\n'));
        return out.append(logs.isEmpty() ? "없음\n" : "").toString();
    }
}
