package io.incidenthub.analysis;

import io.incidenthub.config.HubProperties;
import io.incidenthub.connector.Connector;
import io.incidenthub.connector.Settings;
import org.springframework.boot.context.properties.bind.Bindable;
import org.springframework.core.annotation.Order;
import org.springframework.stereotype.Component;

import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.Map;

@Component
@Order(3)
class PrometheusConnector implements Connector {

    @Override
    public String id() {
        return "prometheus";
    }

    @Override
    public String category() {
        return "지표";
    }

    @Override
    public List<String> requiredSettings() {
        return List.of("url");
    }

    @Override
    public String source() {
        return "metric";
    }

    @Override
    public Duration timeout() {
        return Duration.ofSeconds(20);
    }

    @Override
    public int maxLength() {
        return 8000;
    }

    @Override
    public String onAnalysis(String service, Settings settings, Instant alertAt) {
        var type = Bindable.mapOf(String.class, HubProperties.Query.class);
        Map<String, HubProperties.Query> queries = settings.bind("queries", type)
                .or(() -> settings.global("default-prometheus-queries", type)).orElse(Map.of());
        return queries.isEmpty() ? ""
                : Metrics.describe(new HubProperties.Metrics(settings.get("url"), queries), alertAt,
                Http.authorized(settings));
    }
}
