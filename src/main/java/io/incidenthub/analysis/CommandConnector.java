package io.incidenthub.analysis;

import io.incidenthub.connector.Settings;
import org.springframework.core.annotation.Order;
import org.springframework.stereotype.Component;
import org.springframework.boot.context.properties.bind.Bindable;
import org.springframework.core.ResolvableType;
import java.io.IOException;
import java.time.Duration;
import java.util.Map;
import java.util.stream.Collectors;
import java.util.List;

@Component
@Order(33)
class CommandConnector extends Probe {

    @Override
    public String id() {
        return "command";
    }

    @Override
    public List<String> requiredSettings() {
        return List.of("commands");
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
        return "설정으로 더한 명령";
    }

    @Override
    public Duration timeout() {
        return Duration.ofSeconds(20);
    }

    /** 설정을 적는 사람이 정한 명령만 실행한다. 셸을 거치지 않고, 장애 내용은 명령에 넣지 않는다. */
    @Override
    String read(Settings settings) throws InterruptedException {
        Bindable<Map<String, List<String>>> type = Bindable.of(ResolvableType.forClassWithGenerics(Map.class,
                ResolvableType.forClass(String.class), ResolvableType.forClassWithGenerics(List.class, String.class)));
        Map<String, List<String>> commands = settings.bind("commands", type).orElse(Map.of());
        StringBuilder out = new StringBuilder();
        for (var entry : commands.entrySet()) {
            try {
                var lines = Commands.run(Duration.ofSeconds(8), entry.getValue());
                out.append(entry.getKey()).append(":\n").append(lines.stream().limit(20).map(l -> cut(l, 200))
                        .collect(Collectors.joining("\n"))).append('\n');
            } catch (IOException e) {
                out.append(entry.getKey()).append(": 확인 불가 (명령 실패)\n");
            }
        }
        return out.toString();
    }
}
