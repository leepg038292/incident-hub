package io.incidenthub.analysis;

import org.slf4j.LoggerFactory;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Properties;

/**
 * 지금 이 순간 DB에서 누가 누구를 막고 있는지를 문장으로 만든다. MariaDB의 information_schema를 읽기만 한다.
 * 잠금은 금방 풀리므로 알림이 온 직후에 한 번 찍는다. 조회에 실패하면 0건이 아니라 "확인 불가"다.
 * 계정에는 PROCESS 권한만 있으면 된다. 그때는 주소에 DB 이름을 넣지 않는다(jdbc:mariadb://호스트:포트/).
 */
public final class DbState {

    private static final String TRANSACTIONS = """
            select t.trx_id, t.trx_mysql_thread_id thread, t.trx_state, t.trx_rows_locked, t.trx_query,
                   timestampdiff(second, t.trx_started, now()) age,
                   timestampdiff(second, t.trx_wait_started, now()) waited, p.command, p.time idle
            from information_schema.innodb_trx t
            left join information_schema.processlist p on p.id = t.trx_mysql_thread_id
            order by t.trx_started limit 50""";
    private static final String WAITS =
            "select requesting_trx_id, blocking_trx_id from information_schema.innodb_lock_waits limit 200";

    private record Trx(String thread, String state, long rowsLocked, String query, long age, long waited,
                       String command, long idle) {
    }

    private DbState() {
    }

    /** url이 비어 있으면 빈 글. "file:"로 시작하면 저장해 둔 결과를 읽는다(녹화한 장애를 다시 분석할 때). */
    public static String describe(String url, String user, String password) {
        if (url == null || url.isBlank()) {
            return "";
        }
        String header = "[DB 상태: 알림 직후 한 번 조회]\n";
        try {
            if (url.startsWith("file:")) {
                return Files.readString(Path.of(url.substring(5)));
            }
            Properties login = new Properties();
            login.setProperty("user", user == null ? "" : user);
            login.setProperty("password", password == null ? "" : password);
            login.setProperty("connectTimeout", "3000");
            login.setProperty("socketTimeout", "3000");
            try (Connection db = DriverManager.getConnection(url, login); Statement sql = db.createStatement()) {
                return header + read(sql);
            }
        } catch (SQLException | IOException e) {
            LoggerFactory.getLogger(DbState.class).warn("DB 상태를 읽지 못했습니다. {}", e.getMessage());
            return header + "확인 불가 (" + e.getClass().getSimpleName() + ")\n";
        }
    }

    private static String read(Statement sql) throws SQLException {
        Map<String, Trx> open = new LinkedHashMap<>();
        try (ResultSet r = sql.executeQuery(TRANSACTIONS)) {
            while (r.next()) {
                open.put(r.getString("trx_id"), new Trx(r.getString("thread"), r.getString("trx_state"),
                        r.getLong("trx_rows_locked"), r.getString("trx_query"), r.getLong("age"),
                        r.getLong("waited"), r.getString("command"), r.getLong("idle")));
            }
        }
        // 막는 트랜잭션 -> 기다리는 트랜잭션들
        Map<String, List<String>> waits = new LinkedHashMap<>();
        try (ResultSet r = sql.executeQuery(WAITS)) {
            while (r.next()) {
                waits.computeIfAbsent(r.getString(2), k -> new ArrayList<>()).add(r.getString(1));
            }
        }
        long waiting = waits.values().stream().flatMap(List::stream).distinct().count();
        StringBuilder out = new StringBuilder()
                .append("열린 트랜잭션 ").append(open.size()).append("개, 잠금을 기다리는 트랜잭션 ").append(waiting).append("개\n");
        if (waits.isEmpty()) {
            out.append("조회한 순간에는 잠금 대기가 없었음\n");
        }
        waits.forEach((blocker, waiters) -> {
            Trx b = open.get(blocker);
            if (b == null || b.state().equals("LOCK WAIT")) {
                return; // 자기도 기다리는 것은 뿌리가 아니다.
            }
            out.append("막고 있는 세션 ").append(b.thread()).append(": 트랜잭션 ").append(b.age()).append("초째, 잠근 행 ")
                    .append(b.rowsLocked()).append("개, ")
                    .append(b.query() == null ? "실행 중인 SQL 없음(커밋 안 하고 " + b.idle() + "초째 대기)"
                            : "실행 중인 SQL `" + mask(b.query()) + "`")
                    .append('\n');
            waiters.stream().map(open::get).filter(w -> w != null).limit(3).forEach(w ->
                    out.append("  이 세션을 ").append(w.waited()).append("초째 기다림: `").append(mask(w.query())).append("`\n"));
            if (waiters.size() > 3) {
                out.append("  … 외 ").append(waiters.size() - 3).append("개\n");
            }
        });
        return out.toString();
    }

    /** SQL에 든 값(이름, 토큰, ID 등)은 모델에 보내지 않는다. */
    static String mask(String query) {
        if (query == null) {
            return "(없음)";
        }
        String masked = query.replaceAll("'(?:[^'\\\\]|\\\\.|'')*'|\"(?:[^\"\\\\]|\\\\.)*\"", "?")
                .replaceAll("\\b\\d+(\\.\\d+)?\\b", "?")
                .replaceAll("\\s+", " ").strip();
        return masked.length() > 160 ? masked.substring(0, 160) + "…" : masked;
    }

    /** 녹화 스크립트가 같은 코드로 상태를 저장할 때 쓴다. */
    public static void main(String[] args) {
        System.out.print(describe(args[0], args[1], args[2]));
    }
}
