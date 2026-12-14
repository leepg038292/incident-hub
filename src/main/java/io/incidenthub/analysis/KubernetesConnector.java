package io.incidenthub.analysis;

import io.incidenthub.connector.Settings;
import org.springframework.core.annotation.Order;
import org.springframework.stereotype.Component;
import java.io.IOException;
import java.time.Duration;
import java.util.stream.Collectors;
import java.util.List;

@Component
@Order(29)
class KubernetesConnector extends Probe {

    @Override
    public String id() {
        return "kubernetes";
    }

    @Override
    public List<String> requiredSettings() {
        return List.of("namespace");
    }

    @Override
    public String source() {
        return "container";
    }

    @Override
    public String category() {
        return "컨테이너";
    }

    @Override
    String title() {
        return "Kubernetes 상태";
    }

    @Override
    public Duration timeout() {
        return Duration.ofSeconds(20);
    }

    @Override
    String read(Settings settings) throws IOException, InterruptedException {
        String kubectl = orDefault(settings, "command", "kubectl");
        String namespace = settings.get("namespace");
        List<String> pods = Commands.run(Duration.ofSeconds(8), List.of(kubectl, "get", "pods", "-n=" + namespace, "--no-headers"));
        List<String> events = Commands.run(Duration.ofSeconds(8), List.of(kubectl, "get", "events", "-n=" + namespace,
                "--field-selector=type=Warning", "--sort-by=.lastTimestamp", "--no-headers"));
        return "파드:\n" + pods.stream().limit(20).map(l -> cut(l, 160)).collect(Collectors.joining("\n"))
                + "\n경고 이벤트:\n" + events.subList(Math.max(0, events.size() - 10), events.size()).stream()
                .map(l -> cut(l, 200)).collect(Collectors.joining("\n")) + "\n";
    }
}
