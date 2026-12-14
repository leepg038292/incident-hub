package io.incidenthub.analysis;

import io.incidenthub.connector.Connectors;
import io.incidenthub.incident.Masker;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.boot.context.event.ApplicationReadyEvent;
import org.springframework.context.event.EventListener;
import org.springframework.stereotype.Component;

import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Instant;
import java.util.LinkedHashMap;
import java.util.Map;

/** HUB_CHECK=true로 켜면 시작할 때 켜진 도구를 한 번씩 읽어 결과를 출력한다. 장애가 나기 전에 설정을 확인한다. */
@Component
@ConditionalOnProperty("hub.check")
class ConnectionCheck {

    private static final Logger log = LoggerFactory.getLogger(ConnectionCheck.class);

    private final Connectors connectors;
    ConnectionCheck(Connectors connectors) {
        this.connectors = connectors;
    }

    @EventListener(ApplicationReadyEvent.class)
    void run() {
        connectors.services().forEach(service -> log.info("\n{}", report(service)));
    }

    String report(String service) {
        Map<String, String> found = new LinkedHashMap<>(connectors.onAlert(service));
        connectors.onAnalysis(service, Instant.now()).forEach((source, text) -> found.merge(source, text, String::concat));
        connectors.active(service, "git").ifPresent(git -> found.put("code", git(git.get("repo"), git.get("ref"))));
        connectors.active(service, "logfile").ifPresent(file -> found.put("log", logfile(Path.of(file.get("path")))));
        StringBuilder out = new StringBuilder("===== 연결 점검: ").append(service).append(" =====\n");
        if (found.isEmpty()) {
            return out.append("켜진 연결 도구가 없습니다.\n").toString();
        }
        found.values().forEach(text -> out.append(Masker.mask(text, 3000)).append('\n'));
        long failed = out.toString().lines().filter(line -> line.contains("확인 불가")).count();
        return out.append("===== ").append(service).append(": \"확인 불가\" ").append(failed).append("건 =====").toString();
    }

    private static String git(String repo, String ref) {
        try {
            return "[git] 읽음. 커밋 " + CodeRepo.open(repo, ref.isBlank() ? "HEAD" : ref, null).ref() + "\n";
        } catch (RuntimeException e) {
            return "[git] 확인 불가 (" + repo + ": git 저장소가 아니거나 ref가 없음)\n";
        }
    }

    private static String logfile(Path path) {
        return Files.isReadable(path) && Files.isRegularFile(path) ? "[logfile] 읽을 수 있음: " + path + "\n"
                : "[logfile] 확인 불가 (파일이 없거나 권한 없음: " + path + ")\n";
    }
}
