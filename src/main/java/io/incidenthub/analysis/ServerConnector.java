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
        out.append(topProcesses());
        return out.toString();
    }

    /**
     * 서버 CPU가 높은데 앱 CPU는 낮을 때 범인을 가리려고 CPU와 메모리를 많이 쓰는 프로세스를 읽는다.
     * 명령줄 인자에는 비밀번호가 들어 있을 수 있어 실행 파일 이름(comm)만 쓴다.
     */
    private static String topProcesses() {
        String cpu = run("ps", "-Ao", "pid,pcpu,pmem,comm", "-r");
        if (cpu == null) {
            cpu = run("ps", "-eo", "pid,pcpu,pmem,comm", "--sort=-pcpu");
        }
        if (cpu == null) {
            return "프로세스 목록: 확인 불가 (ps 실행 실패)\n";
        }
        String mem = run("ps", "-Ao", "pid,pcpu,pmem,comm", "-m");
        if (mem == null) {
            mem = run("ps", "-eo", "pid,pcpu,pmem,comm", "--sort=-pmem");
        }
        return "CPU를 많이 쓰는 프로세스:\n" + format(cpu, 5) + (mem == null ? "" : "메모리를 많이 쓰는 프로세스:\n" + format(mem, 5));
    }

    /** ps 출력의 첫 줄(머리글)을 건너뛰고 위에서 count개를 "이름 pid CPU% 메모리%"로 적는다. */
    static String format(String psOutput, int count) {
        StringBuilder out = new StringBuilder();
        int shown = 0;
        for (String line : psOutput.split("\n")) {
            String[] f = line.strip().split("\\s+", 4);
            if (f.length < 4 || !f[0].matches("\\d+")) {
                continue;
            }
            String name = f[3].substring(f[3].lastIndexOf('/') + 1);
            out.append("  ").append(name).append(" (pid ").append(f[0]).append(") CPU ").append(f[1]).append("%, 메모리 ")
                    .append(f[2]).append("%\n");
            if (++shown == count) {
                break;
            }
        }
        return out.toString();
    }

    private static String run(String... command) {
        try {
            Process process = new ProcessBuilder(command).redirectErrorStream(true).start();
            if (!process.waitFor(5, java.util.concurrent.TimeUnit.SECONDS)) {
                process.destroyForcibly();
                return null;
            }
            return process.exitValue() == 0 ? new String(process.getInputStream().readAllBytes()) : null;
        } catch (IOException | InterruptedException e) {
            return null;
        }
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
