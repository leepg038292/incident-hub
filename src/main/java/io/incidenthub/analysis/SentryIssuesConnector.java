package io.incidenthub.analysis;

import io.incidenthub.connector.Settings;
import org.springframework.core.annotation.Order;
import org.springframework.stereotype.Component;
import tools.jackson.databind.json.JsonMapper;
import java.util.List;

@Component
@Order(36)
class SentryIssuesConnector extends Probe {

    @Override
    public String id() {
        return "sentry-issues";
    }

    @Override
    public List<String> requiredSettings() {
        return List.of("token", "org", "project");
    }

    @Override
    public String source() {
        return "errors";
    }

    @Override
    public String category() {
        return "에러";
    }

    @Override
    String title() {
        return "Sentry의 최근 24시간 이슈";
    }

    @Override
    String read(Settings settings) {
        String body = Http.authorized("", "", settings.get("token")).get()
                .uri(orDefault(settings, "url", "https://sentry.io")
                        + "/api/0/projects/{org}/{project}/issues/?query=is:unresolved&statsPeriod=24h&sort=freq&limit=10",
                        settings.get("org"), settings.get("project"))
                .retrieve().body(String.class);
        StringBuilder out = new StringBuilder();
        JsonMapper.shared().readTree(body).forEach(i -> out.append(cut(i.path("title").asString(""), 150))
                .append(": ").append(i.path("count").asString("?")).append("번, 영향 사용자 ").append(i.path("userCount").asInt(0))
                .append("명, 처음 ").append(i.path("firstSeen").asString("")).append(", 마지막 ").append(i.path("lastSeen").asString(""))
                .append('\n'));
        return out.isEmpty() ? "해결 안 된 이슈 없음\n" : out.toString();
    }
}
