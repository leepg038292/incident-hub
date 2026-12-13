package io.incidenthub.analysis;

import org.slf4j.LoggerFactory;

import java.sql.SQLException;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneId;
import java.time.format.DateTimeFormatter;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;

/**
 * 알림 직후 한 번 찍는 것으로는 그 전에 풀린 잠금을 못 본다. 평소에 주기적으로 본 잠금 대기를 최근 것만 메모리에 남긴다.
 * 주기보다 짧게 걸렸다 풀리는 잠금은 놓칠 수 있고, hub를 다시 켜면 기록은 사라진다.
 */
public class DbHistory {

    static final Duration KEEP = Duration.ofMinutes(10);
    private static final DateTimeFormatter TIME = DateTimeFormatter.ofPattern("HH:mm:ss").withZone(ZoneId.systemDefault());

    private record Log(Instant since, Instant last, int samples, int failures, List<DbState.Seen> seen) {
    }

    private final Map<String, Log> logs = new ConcurrentHashMap<>();

    public void observe(String name, String url, String user, String password) {
        Instant now = Instant.now();
        List<DbState.Seen> found = List.of();
        boolean failed = false;
        try {
            found = DbState.sample(url, user, password);
        } catch (SQLException e) {
            failed = true;
            LoggerFactory.getLogger(DbHistory.class).debug("DB 상태를 읽지 못했습니다. {}", e.getMessage());
        }
        add(name, now, found, failed);
    }

    void add(String name, Instant now, List<DbState.Seen> found, boolean failed) {
        logs.compute(name, (key, log) -> {
            Instant since = log == null ? now : log.since();
            List<DbState.Seen> seen = new ArrayList<>(log == null ? List.of() : log.seen());
            seen.removeIf(s -> s.at().isBefore(now.minus(KEEP)));
            seen.addAll(found);
            return new Log(since, now, (log == null ? 0 : log.samples()) + 1,
                    (log == null ? 0 : log.failures()) + (failed ? 1 : 0), seen);
        });
    }

    /** 막은 세션마다 한 덩어리. 기록이 없으면 빈 글. */
    public String describe(String name, Instant now) {
        Log log = logs.get(name);
        if (log == null) {
            return "";
        }
        Instant from = log.since().isAfter(now.minus(KEEP)) ? log.since() : now.minus(KEEP);
        StringBuilder out = new StringBuilder("[평소에 주기적으로 본 잠금 대기: ").append(TIME.format(from)).append("부터 ")
                .append(TIME.format(now)).append("까지]\n");
        if (log.failures() > 0) {
            out.append("조회 실패가 있었음(누적 ").append(log.failures()).append("번). 빠진 구간이 있을 수 있음\n");
        }
        Map<String, List<DbState.Seen>> byBlocker = new LinkedHashMap<>();
        log.seen().stream().filter(s -> !s.at().isBefore(now.minus(KEEP)))
                .forEach(s -> byBlocker.computeIfAbsent(s.blocker(), k -> new ArrayList<>()).add(s));
        if (byBlocker.isEmpty()) {
            return out.append(log.failures() == log.samples() ? "확인 불가\n" : "이 구간에 본 잠금 대기 없음\n").toString();
        }
        byBlocker.values().stream().skip(Math.max(0, byBlocker.size() - 3)).forEach(list -> {
            DbState.Seen most = list.stream().reduce((a, b) -> b.waiters() >= a.waiters() ? b : a).orElseThrow();
            out.append(TIME.format(list.getFirst().at())).append(" ~ ").append(TIME.format(list.getLast().at()))
                    .append(" 관찰, 동시에 기다린 트랜잭션 최대 ").append(most.waiters()).append("개. ")
                    // 위의 "알림 직후 조회"와 같은 잠금을 반복으로 읽지 않게 한다.
                    .append(Duration.between(list.getLast().at(), now).toSeconds() <= 10
                            ? "알림 때까지 이어진 잠금 한 건(반복이 아님). " : "알림 전에 끝남. ")
                    .append("그때의 모습:\n")
                    .append(most.detail());
        });
        return out.toString();
    }
}
