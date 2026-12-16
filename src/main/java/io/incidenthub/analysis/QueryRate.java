package io.incidenthub.analysis;

import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Properties;
import java.util.concurrent.ConcurrentHashMap;

/**
 * DB가 초당 SELECT를 몇 번 받았는지를 평소와 알림 직전으로 나눠 적는다. 쿼리별 통계(performance_schema)가 꺼진 DB에서도
 * 읽을 수 있는 전역 카운터(Com_select)만 쓴다. 요청 수와 나누면 요청당 쿼리 수, 즉 반복 조회(N+1)를 의심할 근거가 된다.
 * 카운터는 서버를 켠 뒤 누적이라, 주기적으로 읽어 차이를 낸다. hub를 다시 켜면 기록이 사라지고, 읽기 실패 구간은 비어 있다.
 */
public class QueryRate {

    static final Duration KEEP = Duration.ofMinutes(10);
    /** "알림 직전"으로 보는 구간 */
    static final Duration RECENT = Duration.ofSeconds(60);

    record Sample(Instant at, long selects) {
    }

    private final Map<String, List<Sample>> samples = new ConcurrentHashMap<>();

    public void observe(String name, String url, String user, String password) {
        try {
            add(name, Instant.now(), read(url, user, password));
        } catch (SQLException e) {
            // 읽지 못한 구간은 비어 있는 채로 둔다. 설명에서 표본이 모자라면 확인 불가로 쓴다.
        }
    }

    void add(String name, Instant at, long selects) {
        samples.compute(name, (key, old) -> {
            List<Sample> list = new ArrayList<>(old == null ? List.of() : old);
            // 서버를 다시 켜면 카운터가 줄어든다. 이전 기록은 이어 쓸 수 없으니 버린다.
            if (!list.isEmpty() && selects < list.getLast().selects()) {
                list.clear();
            }
            list.removeIf(s -> s.at().isBefore(at.minus(KEEP)));
            list.add(new Sample(at, selects));
            return list;
        });
    }

    /** 표본이 없으면 빈 글. 있으면 평소와 알림 직전의 초당 SELECT 수. */
    public String describe(String name, Instant now) {
        List<Sample> list = samples.get(name);
        if (list == null || list.isEmpty()) {
            return "";
        }
        Instant cut = now.minus(RECENT);
        Sample first = list.getFirst();
        Sample last = list.getLast();
        Sample before = list.stream().filter(s -> !s.at().isAfter(cut)).reduce((a, b) -> b).orElse(null);
        StringBuilder out = new StringBuilder("[DB가 받은 SELECT 횟수(전역 카운터 차이): 최근 ").append(KEEP.toMinutes()).append("분 안에서]\n");
        if (before == null || Duration.between(first.at(), last.at()).toSeconds() < 30) {
            return out.append("표본이 모자라 비교 불가(hub를 켠 지 얼마 안 됐거나 읽기 실패)\n").toString();
        }
        double recent = rate(before, last);
        double usual = rate(first, before);
        out.append(String.format("알림 직전 %d초: 초당 %.1f회, 그 전: 초당 %.1f회%n", RECENT.toSeconds(), recent, usual));
        out.append("요청 수와 나눠야 요청당 쿼리 수가 나온다. 이 값만으로는 반복 조회인지, 요청이 늘어서인지 가릴 수 없다.\n");
        return out.toString();
    }

    private static double rate(Sample a, Sample b) {
        double seconds = Math.max(1, Duration.between(a.at(), b.at()).toMillis() / 1000.0);
        return (b.selects() - a.selects()) / seconds;
    }

    private static long read(String url, String user, String password) throws SQLException {
        Properties login = new Properties();
        login.setProperty("user", user == null ? "" : user);
        login.setProperty("password", password == null ? "" : password);
        login.setProperty("connectTimeout", "3000");
        login.setProperty("socketTimeout", "3000");
        try (Connection db = DriverManager.getConnection(url, login); Statement sql = db.createStatement();
             ResultSet r = sql.executeQuery("show global status like 'Com_select'")) {
            if (!r.next()) {
                throw new SQLException("Com_select 없음");
            }
            return r.getLong(2);
        }
    }
}
