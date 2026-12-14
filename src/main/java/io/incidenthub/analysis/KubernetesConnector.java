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

    private static String usage(String kubectl, String namespace) throws InterruptedException {
        try {
            return Commands.run(Duration.ofSeconds(5), List.of(kubectl, "top", "pods", "-n=" + namespace, "--no-headers"))
                    .stream().limit(20).map(l -> cut(l, 120)).collect(Collectors.joining("\n")) + "\n";
        } catch (IOException e) {
            // metrics-server가 없으면 여기만 실패한다.
            return "확인 불가\n";
        }
    }

    /** 다시 켜졌거나 정상이 아닌 파드 3개까지의 최근 에러 줄 */
    private static String problemLogs(String kubectl, String namespace, List<String> pods) throws InterruptedException {
        StringBuilder out = new StringBuilder();
        for (String pod : pods.stream().map(l -> l.strip().split("\\s+"))
                .filter(v -> v.length > 3 && (!v[2].equals("Running") && !v[2].equals("Completed") || !v[3].equals("0")))
                .map(v -> v[0]).limit(3).toList()) {
            try {
                var errors = Commands.run(Duration.ofSeconds(4), List.of(kubectl, "logs", pod, "-n=" + namespace, "--since=15m", "--tail=200"))
                        .stream().filter(l -> l.matches("(?i).*(error|warn|fatal|exception|oom|killed|refused).*")).toList();
                errors.subList(Math.max(0, errors.size() - 5), errors.size())
                        .forEach(l -> out.append(pod).append(" 로그: ").append(cut(l, 200)).append('\n'));
            } catch (IOException e) {
                out.append(pod).append(" 로그: 확인 불가\n");
            }
        }
        return out.toString();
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
                .map(l -> cut(l, 200)).collect(Collectors.joining("\n")) + "\n"
                + "사용량:\n" + usage(kubectl, namespace) + problemLogs(kubectl, namespace, pods);
    }
}
