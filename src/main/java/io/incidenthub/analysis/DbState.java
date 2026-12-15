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
import java.time.Duration;
import java.time.Instant;
import java.time.LocalDateTime;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Properties;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * 지금 이 순간 DB에서 누가 누구를 막고 있는지를 문장으로 만든다. MariaDB의 information_schema를 읽기만 한다.
 * 잠금은 금방 풀리므로 알림이 온 직후에 한 번 찍는다. 조회에 실패하면 0건이 아니라 "확인 불가"다.
 * 계정에는 PROCESS 권한만 있으면 된다. 그때는 주소에 DB 이름을 넣지 않는다(jdbc:mariadb://호스트:포트/).
 */
public final class DbState {

    private static final String TRANSACTIONS = """
            select t.trx_id, t.trx_mysql_thread_id thread, t.trx_state, t.trx_rows_locked, t.trx_query,
                   timestampdiff(second, t.trx_started, now()) age,
                   timestampdiff(second, t.trx_wait_started, now()) waited, p.command, p.time idle, concat(p.user, '@', substring_index(p.host, ':', 1)) who
            from information_schema.innodb_trx t
            left join information_schema.processlist p on p.id = t.trx_mysql_thread_id
            order by t.trx_started limit 50""";
    private static final String WAITS =
            "select requesting_trx_id, blocking_trx_id from information_schema.innodb_lock_waits limit 200";

    private record Trx(String thread, String state, long rowsLocked, String query, long age, long waited,
                       String command, long idle, String who) {
    }

    private static final Pattern DEADLOCK = Pattern.compile(
            "LATEST DETECTED DEADLOCK\\n-+\\n(\\d{4}-\\d\\d-\\d\\d) +(\\d\\d:\\d\\d:\\d\\d)[^\\n]*\\n(.*?)\\n-+\\nTRANSACTIONS", Pattern.DOTALL);
    /** "query id N host user state" 다음 줄이 SQL이고, 다음 "***" 앞까지다. */
    private static final Pattern DEADLOCK_QUERY = Pattern.compile("query id \\d+[^\\n]*\\n(.*?)(?=\\n\\*\\*\\*|\\z)", Pattern.DOTALL);

    private DbState() {
    }

    /** 평소에 주기적으로 본 잠금 대기 한 건 */
    record Seen(Instant at, String blocker, String detail, int waiters) {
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
            try (Connection db = connect(url, user, password); Statement sql = db.createStatement()) {
                return header + read(sql) + deadlock(sql);
            }
        } catch (SQLException | IOException e) {
            LoggerFactory.getLogger(DbState.class).warn("DB 상태를 읽지 못했습니다. {}", e.getMessage());
            return header + "확인 불가 (" + e.getClass().getSimpleName() + ")\n";
        }
    }

    private static Connection connect(String url, String user, String password) throws SQLException {
        Properties login = new Properties();
        login.setProperty("user", user == null ? "" : user);
        login.setProperty("password", password == null ? "" : password);
        login.setProperty("connectTimeout", "3000");
        login.setProperty("socketTimeout", "3000");
        return DriverManager.getConnection(url, login);
    }

    /** 지금 잠금을 막고 있는 세션들. 주기적으로 불러 기록을 남긴다. */
    static List<Seen> sample(String url, String user, String password) throws SQLException {
        try (Connection db = connect(url, user, password); Statement sql = db.createStatement()) {
            Map<String, Trx> open = transactions(sql);
            Instant now = Instant.now();
            List<Seen> seen = new ArrayList<>();
            blockers(sql, open).forEach((b, waiters) -> seen.add(new Seen(now, b.thread(), describe(b, waiters, false), waiters.size())));
            return seen;
        }
    }

    private static Map<String, Trx> transactions(Statement sql) throws SQLException {
        Map<String, Trx> open = new LinkedHashMap<>();
        try (ResultSet r = sql.executeQuery(TRANSACTIONS)) {
            while (r.next()) {
                open.put(r.getString("trx_id"), new Trx(r.getString("thread"), r.getString("trx_state"),
                        r.getLong("trx_rows_locked"), r.getString("trx_query"), r.getLong("age"),
                        r.getLong("waited"), r.getString("command"), r.getLong("idle"), r.getString("who")));
            }
        }
        return open;
    }

    /** 막는 트랜잭션 -> 기다리는 트랜잭션들. 자기도 기다리는 것은 뿌리가 아니라 뺀다. */
    private static Map<Trx, List<Trx>> blockers(Statement sql, Map<String, Trx> open) throws SQLException {
        Map<String, List<String>> waits = new LinkedHashMap<>();
        try (ResultSet r = sql.executeQuery(WAITS)) {
            while (r.next()) {
                waits.computeIfAbsent(r.getString(2), k -> new ArrayList<>()).add(r.getString(1));
            }
        }
        Map<Trx, List<Trx>> roots = new LinkedHashMap<>();
        waits.forEach((blocker, waiters) -> {
            Trx b = open.get(blocker);
            if (b != null && !b.state().equals("LOCK WAIT")) {
                roots.put(b, waiters.stream().map(open::get).filter(w -> w != null).toList());
            }
        });
        return roots;
    }

    private static String read(Statement sql) throws SQLException {
        Map<String, Trx> open = transactions(sql);
        Map<Trx, List<Trx>> roots = blockers(sql, open);
        long waiting = open.values().stream().filter(t -> t.state().equals("LOCK WAIT")).count();
        StringBuilder out = new StringBuilder()
                .append("열린 트랜잭션 ").append(open.size()).append("개")
                // 방금 시작한 것을 오래 붙잡은 것으로 읽지 않게 나이를 적는다.
                .append(open.isEmpty() ? "" : "(가장 오래된 것 " + open.values().stream().mapToLong(Trx::age).max().orElse(0) + "초째)")
                .append(", 잠금을 기다리는 트랜잭션 ").append(waiting).append("개\n");
        if (roots.isEmpty()) {
            out.append("조회한 순간에는 잠금 대기가 없었음\n");
        }
        roots.forEach((b, waiters) -> out.append(describe(b, waiters, true)));
        return out.toString();
    }

    private static String describe(Trx b, List<Trx> waiters, boolean now) {
        StringBuilder out = new StringBuilder("막고 있는 세션 ").append(b.thread())
                .append(" (접속 ").append(b.who()).append("): 트랜잭션 ").append(b.age()).append("초째, 잠근 행 ")
                .append(b.rowsLocked()).append("개, ")
                .append(b.query() == null ? "실행 중인 SQL 없음(커밋 안 하고 " + b.idle() + "초째 대기)"
                        : "실행 중인 SQL `" + mask(b.query()) + "`")
                .append('\n');
        waiters.stream().limit(3).forEach(w -> out.append("  이 세션을 ").append(now ? w.waited() + "초째 " : "")
                .append("기다림 (접속 ").append(w.who()).append("): `").append(mask(w.query())).append("`\n"));
        if (waiters.size() > 3) {
            out.append("  … 외 ").append(waiters.size() - 3).append("개\n");
        }
        return out.toString();
    }

    /** 가장 최근 데드락. MariaDB는 마지막 1건만 남기므로, 오래된 것은 이번 장애와 무관해서 뺀다. */
    private static String deadlock(Statement sql) {
        try {
            LocalDateTime now;
            try (ResultSet r = sql.executeQuery("select now()")) {
                r.next();
                now = r.getTimestamp(1).toLocalDateTime();
            }
            try (ResultSet r = sql.executeQuery("show engine innodb status")) {
                return r.next() ? latestDeadlock(r.getString("Status"), now) : "";
            }
        } catch (SQLException e) {
            return "데드락 기록: 확인 불가\n";
        }
    }

    static String latestDeadlock(String status, LocalDateTime now) {
        Matcher section = DEADLOCK.matcher(status);
        if (!section.find()) {
            return "";
        }
        LocalDateTime at = LocalDateTime.parse(section.group(1) + "T" + section.group(2));
        // now는 DB의 시계다. 시간대 차이 없이 비교한다.
        if (Duration.between(at, now).toMinutes() >= 15) {
            return "";
        }
        StringBuilder out = new StringBuilder("가장 최근 데드락 (DB 시각 ").append(at.toString().replace('T', ' ')).append(")\n");
        List<Tx> transactions = new ArrayList<>();
        for (String block : section.group(3).split("\\*\\*\\* (?:\\(\\d\\) )?TRANSACTION:")) {
            if (block.isBlank() || !TX_ID.matcher(block).find()) {
                continue;
            }
            transactions.add(Tx.of(block));
        }
        for (int i = 0; i < transactions.size(); i++) {
            Tx tx = transactions.get(i);
            out.append("  트랜잭션 ").append(i + 1).append(tx.seconds == null ? "" : " (" + tx.seconds + "초째)")
                    .append("의 SQL: `").append(mask(tx.query)).append("`\n");
            if (tx.waiting != null) {
                out.append("    기다린 잠금: ").append(tx.waiting).append('\n');
                int holder = indexOf(transactions, tx.waiting.holderId);
                if (holder >= 0) {
                    out.append("    그 잠금을 쥔 쪽: 트랜잭션 ").append(holder + 1).append('\n');
                }
            }
        }
        out.append(cycle(transactions));
        Matcher victim = Pattern.compile("WE ROLL BACK TRANSACTION \\((\\d+)\\)").matcher(section.group(3));
        if (victim.find()) {
            out.append("  DB가 ").append(victim.group(1)).append("번째 트랜잭션을 되돌림\n");
        }
        return out.toString();
    }

    private static final Pattern TX_ID = Pattern.compile("TRANSACTION (\\d+)");
    private static final Pattern LOCK = Pattern.compile(
            "RECORD LOCKS space id \\d+ page no (\\d+) n bits \\d+ index (\\S+) of table (\\S+) trx id (\\d+) lock_mode (\\S+)([^\\n]*)"
                    + "(?:\\nRecord lock, heap no (\\d+))?");
    private static final Pattern ACTIVE = Pattern.compile("ACTIVE (\\d+) sec");

    /** 잠금 하나. 레코드의 값은 읽지 않고 위치(페이지와 번호)만 쓴다. */
    private record Lock(String table, String index, String mode, String page, String heap, String holderId) {
        String place() {
            return page + "/" + heap;
        }

        @Override
        public String toString() {
            return table + " " + index + " " + mode + " (페이지 " + page + ", 레코드 번호 " + heap + ")";
        }
    }

    private static final class Tx {
        String id;
        String seconds;
        String query = "";
        Lock waiting;

        static Tx of(String block) {
            Tx tx = new Tx();
            Matcher id = TX_ID.matcher(block);
            if (id.find()) {
                tx.id = id.group(1);
            }
            Matcher active = ACTIVE.matcher(block);
            tx.seconds = active.find() ? active.group(1) : null;
            Matcher query = DEADLOCK_QUERY.matcher(block);
            if (query.find()) {
                tx.query = query.group(1).split("\\n\\*\\*\\*")[0];
            }
            int wait = block.indexOf("WAITING FOR THIS LOCK TO BE GRANTED");
            if (wait >= 0) {
                String rest = block.substring(wait);
                Matcher lock = LOCK.matcher(rest);
                if (lock.find()) {
                    String conflict = null;
                    int other = rest.indexOf("CONFLICTING WITH");
                    if (other >= 0) {
                        Matcher held = LOCK.matcher(rest.substring(other));
                        conflict = held.find() ? held.group(4) : null;
                    }
                    tx.waiting = new Lock(lock.group(3), lock.group(2), lock.group(5),
                            lock.group(1), lock.group(7) == null ? "?" : lock.group(7), conflict);
                }
            }
            return tx;
        }
    }

    private static int indexOf(List<Tx> transactions, String id) {
        for (int i = 0; i < transactions.size(); i++) {
            if (transactions.get(i).id != null && transactions.get(i).id.equals(id)) {
                return i;
            }
        }
        return -1;
    }

    /** 서로 상대가 쥔 잠금을 기다리는지, 같은 레코드를 두고 다툰 것인지를 코드가 가려 적는다. */
    private static String cycle(List<Tx> transactions) {
        if (transactions.size() != 2 || transactions.get(0).waiting == null || transactions.get(1).waiting == null) {
            return "";
        }
        Lock a = transactions.get(0).waiting;
        Lock b = transactions.get(1).waiting;
        boolean mutual = indexOf(transactions, a.holderId) == 1 && indexOf(transactions, b.holderId) == 0;
        if (!mutual) {
            return "";
        }
        return a.table.equals(b.table) && !a.place().equals(b.place())
                ? "  서로 상대가 쥔 레코드를 기다림: 같은 테이블의 서로 다른 레코드를 반대 순서로 잠근 순환\n"
                : "  서로 상대가 쥔 잠금을 기다림\n";
    }

    /** SQL에 든 값(이름, 토큰, ID 등)은 모델에 보내지 않는다. */
    static String mask(String query) {
        if (query == null) {
            return "(없음)";
        }
        String masked = query.replaceAll("'(?:[^'\\\\]|\\\\.|'')*'|\"(?:[^\"\\\\]|\\\\.)*\"", "?")
                // 주석에는 사용자 번호나 토큰이 들어올 수 있다.
                .replaceAll("(?s)/\\*.*?(\\*/|$)|(--|#) [^\\n]*", " ")
                .replaceAll("\\b\\d+(\\.\\d+)?\\b", "?")
                .replaceAll("\\s+", " ").strip();
        return masked.length() > 160 ? masked.substring(0, 160) + "…" : masked;
    }

    /** 녹화 스크립트가 같은 코드로 상태를 저장할 때 쓴다. */
    public static void main(String[] args) throws Exception {
        if (args.length < 4) {
            System.out.print(describe(args[0], args[1], args[2]));
            return;
        }
        // watch: 표준 입력이 닫힐 때까지 5초마다 기록하고, 닫히면 "지금 상태 + 기록"을 출력한다.
        DbHistory history = new DbHistory();
        Thread sampler = new Thread(() -> {
            try {
                while (true) {
                    history.observe(args[0], args[0], args[1], args[2]);
                    Thread.sleep(5000);
                }
            } catch (InterruptedException ignored) {
                // 끝
            }
        });
        sampler.setDaemon(true);
        sampler.start();
        while (System.in.read() >= 0) {
            // 닫힐 때까지 기다린다.
        }
        System.out.print(describe(args[0], args[1], args[2]) + history.describe(args[0], Instant.now()));
    }
}
