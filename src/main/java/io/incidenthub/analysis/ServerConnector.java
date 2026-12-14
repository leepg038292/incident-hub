package io.incidenthub.analysis;

import io.incidenthub.connector.Settings;
import org.springframework.core.annotation.Order;
import org.springframework.stereotype.Component;
import java.io.IOException;
import java.lang.management.ManagementFactory;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;

@Component
@Order(20)
class ServerConnector extends Probe {

    @Override
    public String id() {
        return "server";
    }

    @Override
    public List<String> requiredSettings() {
        return List.of("disks");
    }

    @Override
    public String source() {
        return "server";
    }

    @Override
    public String category() {
        return "서버";
    }

    @Override
    String title() {
        return "서버 상태";
    }

    @Override
    String read(Settings settings) throws IOException {
        StringBuilder out = new StringBuilder();
        var os = (com.sun.management.OperatingSystemMXBean) ManagementFactory.getOperatingSystemMXBean();
        out.append("CPU 수: ").append(os.getAvailableProcessors())
                .append(", 1분 평균 부하: ").append(os.getSystemLoadAverage() < 0 ? "값 없음" : String.format("%.1f", os.getSystemLoadAverage())).append('\n')
                .append("메모리: 전체 ").append(gb(os.getTotalMemorySize())).append(", 여유 ").append(available(os.getFreeMemorySize())).append('\n');
        for (String path : settings.get("disks").split(",")) {
            var store = Files.getFileStore(Path.of(path.strip()));
            out.append("디스크 ").append(path.strip()).append(": 전체 ").append(gb(store.getTotalSpace()))
                    .append(", 남음 ").append(gb(store.getUsableSpace())).append('\n');
        }
        return out.toString();
    }

    /** 리눅스의 "여유" 메모리는 캐시를 뺀 값이라 실제로 쓸 수 있는 값을 따로 읽는다. */
    private static String available(long free) throws IOException {
        Path info = Path.of("/proc/meminfo");
        if (Files.isReadable(info)) {
            for (String line : Files.readAllLines(info)) {
                if (line.startsWith("MemAvailable:")) {
                    return gb(Long.parseLong(line.replaceAll("\\D", "")) * 1024);
                }
            }
        }
        return gb(free);
    }

    private static String gb(long bytes) {
        return String.format("%.1fGB", bytes / 1e9);
    }
}
