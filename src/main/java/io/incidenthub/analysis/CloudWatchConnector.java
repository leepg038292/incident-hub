package io.incidenthub.analysis;

import io.incidenthub.connector.Settings;
import org.springframework.core.annotation.Order;
import org.springframework.stereotype.Component;
import java.io.IOException;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.stream.Collectors;
import java.util.List;

@Component
@Order(30)
class CloudWatchConnector extends Probe {

    @Override
    public String id() {
        return "cloudwatch";
    }

    @Override
    public List<String> requiredSettings() {
        return List.of("log-group");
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
        return "AWS CloudWatch";
    }

    @Override
    public Duration timeout() {
        return Duration.ofSeconds(25);
    }

    @Override
    String read(Settings settings) throws IOException, InterruptedException {
        // 키는 설정에 적지 않는다. aws 명령의 기본 인증(역할, 프로필)을 쓴다.
        List<String> base = new ArrayList<>(List.of(orDefault(settings, "command", "aws"), "--output", "text"));
        if (!settings.get("region").isBlank()) {
            base.addAll(List.of("--region", settings.get("region")));
        }
        return "경보 상태인 알람:\n" + aws(base, "cloudwatch", "describe-alarms", "--state-value", "ALARM",
                        "--query", "MetricAlarms[].[AlarmName,StateReason]", "--max-items", "10")
                + "최근 15분 에러 로그:\n" + aws(base, "logs", "filter-log-events", "--log-group-name=" + settings.get("log-group"),
                        "--start-time", String.valueOf(Instant.now().minusSeconds(900).toEpochMilli()),
                        "--filter-pattern", "?ERROR ?Exception ?WARN", "--query", "events[].message", "--max-items", "30");
    }

    private static String aws(List<String> base, String... args) throws IOException, InterruptedException {
        List<String> command = new ArrayList<>(base);
        command.addAll(List.of(args));
        List<String> lines = Commands.run(Duration.ofSeconds(12), command);
        return lines.isEmpty() ? "없음\n" : lines.stream().limit(30).map(l -> cut(l, 200)).collect(Collectors.joining("\n")) + "\n";
    }
}
