package io.incidenthub.sentry;

import io.incidenthub.config.HubProperties;
import org.springframework.stereotype.Component;
import org.springframework.web.client.RestClient;
import tools.jackson.databind.JsonNode;

import java.util.ArrayList;
import java.util.List;
import java.util.Optional;

/** 웹훅에는 제목만 오므로, 이슈의 최신 이벤트를 조회해 스택트레이스를 글로 만든다. */
@Component
public class SentryEvents {

    private final HubProperties.Sentry sentry;
    private final RestClient client = RestClient.create();

    public SentryEvents(HubProperties properties) {
        this.sentry = properties.sentry();
    }

    public record Trace(String text, String traceId, String release) {
    }

    public boolean enabled() {
        return notBlank(sentry.apiToken()) && notBlank(sentry.org());
    }

    public Optional<Trace> latest(String issueId) {
        if (!enabled() || issueId == null || !issueId.matches("\\d+")) {
            return Optional.empty();
        }
        JsonNode event = client.get()
                .uri(sentry.apiBase() + "/api/0/organizations/{org}/issues/{id}/events/latest/", sentry.org(), issueId)
                .header("Authorization", "Bearer " + sentry.apiToken())
                .retrieve().body(JsonNode.class);
        return event == null ? Optional.empty() : Optional.of(format(event));
    }

    static Trace format(JsonNode event) {
        StringBuilder out = new StringBuilder();
        for (JsonNode entry : event.path("entries")) {
            String type = entry.path("type").asString("");
            if (type.equals("message")) {
                out.append(entry.path("data").path("formatted").asString("")).append('\n');
            }
            if (!type.equals("exception")) {
                continue;
            }
            // Sentry는 바깥 호출부터 담으므로 뒤집어서, 터진 곳이 위에 오게 한다.
            List<JsonNode> exceptions = reversed(entry.path("data").path("values"));
            for (JsonNode exception : exceptions) {
                out.append(exception.path("type").asString("")).append(": ")
                        .append(exception.path("value").asString("")).append('\n');
                int withSource = 0;
                List<JsonNode> all = reversed(exception.path("stacktrace").path("frames"));
                // 원인 예외는 앱 코드가 라이브러리 수십 줄 아래에 있어, 앞에서부터 자르면 모두 빠진다.
                // 터진 곳 몇 줄과 앱 코드 줄을 남긴다. 앱 코드 표시가 없으면 앞에서부터 남긴다.
                boolean hasApp = all.stream().anyMatch(f -> f.path("inApp").asBoolean(false));
                int kept = 0;
                int skipped = 0;
                for (int i = 0; i < all.size(); i++) {
                    JsonNode frame = all.get(i);
                    boolean keep = !hasApp || i < 5 || frame.path("inApp").asBoolean(false);
                    if (!keep || kept >= 30) {
                        skipped++;
                        continue;
                    }
                    if (skipped > 0) {
                        out.append("  ... ").append(skipped).append("줄 생략\n");
                        skipped = 0;
                    }
                    kept++;
                    int line = frame.path("lineNo").asInt(0);
                    out.append("  at ").append(frame.path("module").asString("")).append('.')
                            .append(frame.path("function").asString("")).append('(')
                            .append(frame.path("filename").asString("")).append(':').append(line).append(")\n");
                    if (frame.path("inApp").asBoolean(false) && withSource < 3 && !frame.path("context").isEmpty()) {
                        withSource++;
                        for (JsonNode source : frame.path("context")) {
                            out.append("      ").append(source.path(0).asInt()).append(source.path(0).asInt() == line ? " > " : "   ")
                                    .append(source.path(1).asString("")).append('\n');
                        }
                    }
                }
            }
        }
        String traceId = null;
        for (JsonNode tag : event.path("tags")) {
            if (tag.path("key").asString("").equals("traceId")) {
                traceId = tag.path("value").asString(null);
            }
        }
        String release = event.path("release").path("version").asString("");
        return new Trace(out.toString(), traceId, release.isBlank() ? null : release);
    }

    private static List<JsonNode> reversed(JsonNode array) {
        List<JsonNode> list = new ArrayList<>();
        array.forEach(list::add);
        return list.reversed();
    }

    private static boolean notBlank(String value) {
        return value != null && !value.isBlank();
    }
}
