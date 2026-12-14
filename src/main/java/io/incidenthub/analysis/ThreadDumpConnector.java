package io.incidenthub.analysis;

import io.incidenthub.connector.Connector;
import io.incidenthub.connector.Settings;
import org.springframework.core.annotation.Order;
import org.springframework.stereotype.Component;

import java.util.List;

@Component
@Order(1)
class ThreadDumpConnector implements Connector {

    @Override
    public String id() {
        return "threaddump";
    }

    @Override
    public String category() {
        return "JVM";
    }

    @Override
    public List<String> requiredSettings() {
        return List.of("url", "app-package");
    }

    @Override
    public String source() {
        return "thread";
    }

    @Override
    public String onAlert(String service, Settings settings) {
        return ThreadDumps.describe(settings.get("url"), settings.get("app-package"), Http.authorized(settings));
    }
}
