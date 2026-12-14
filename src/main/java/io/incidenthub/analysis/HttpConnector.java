package io.incidenthub.analysis;

import io.incidenthub.connector.Settings;
import org.springframework.core.annotation.Order;
import org.springframework.stereotype.Component;
import org.springframework.boot.context.properties.bind.Bindable;
import java.net.URI;
import java.time.Duration;
import java.util.Map;
import java.util.List;

@Component
@Order(32)
class HttpConnector extends Probe {

    @Override
    public String id() {
        return "http";
    }

    @Override
    public List<String> requiredSettings() {
        return List.of("urls");
    }

    @Override
    public String source() {
        return "custom";
    }

    @Override
    public String category() {
        return "범용";
    }

    @Override
    String title() {
        return "설정으로 더한 HTTP 조회";
    }

    @Override
    public Duration timeout() {
        return Duration.ofSeconds(20);
    }

    @Override
    String read(Settings settings) {
        var urls = settings.bind("urls", Bindable.mapOf(String.class, String.class)).orElse(Map.of());
        var headers = settings.bind("headers", Bindable.mapOf(String.class, String.class)).orElse(Map.of());
        StringBuilder out = new StringBuilder();
        urls.forEach((name, url) -> {
            try {
                String body = Http.client().get().uri(URI.create(url))
                        .headers(h -> headers.forEach(h::set)).retrieve().body(String.class);
                out.append(name).append(": ").append(cut(body == null ? "" : body, 800)).append('\n');
            } catch (RuntimeException e) {
                out.append(name).append(": 확인 불가 (").append(e.getClass().getSimpleName()).append(")\n");
            }
        });
        return out.toString();
    }
}
