package io.incidenthub.analysis;

import io.incidenthub.connector.Settings;
import org.springframework.core.annotation.Order;
import org.springframework.stereotype.Component;
import java.nio.charset.StandardCharsets;
import java.util.List;

@Component
@Order(22)
class ActuatorConnector extends Probe {

    @Override
    public String id() {
        return "actuator";
    }

    @Override
    public List<String> requiredSettings() {
        return List.of("url");
    }

    @Override
    public String source() {
        return "app";
    }

    @Override
    public String category() {
        return "앱";
    }

    @Override
    String title() {
        return "앱 상태(Actuator)";
    }

    @Override
    String read(Settings settings) {
        String base = settings.get("url").replaceAll("/$", "");
        return "health: " + get(settings, base + "/health") + "\ninfo: " + get(settings, base + "/info") + "\n";
    }

    private static String get(Settings settings, String url) {
        try {
            // 상태가 DOWN이면 503이지만 본문에 이유가 있다.
            return Http.authorized(settings).get().uri(url)
                    .exchange((request, response) -> cut(new String(response.getBody().readAllBytes(), StandardCharsets.UTF_8), 1200));
        } catch (RuntimeException e) {
            return "확인 불가 (" + e.getClass().getSimpleName() + ")";
        }
    }
}
