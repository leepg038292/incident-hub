package io.incidenthub.analysis;

import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.util.List;
import java.util.Properties;

/** 정해 둔 조회만 읽기 전용으로 실행해 "이름=값" 줄로 만든다. 한 조회가 권한 때문에 실패해도 나머지는 남는다. */
final class Sql {

    record Query(String name, String sql) {
    }

    private Sql() {
    }

    static String run(String url, String user, String password, List<Query> queries) throws SQLException {
        Properties login = new Properties();
        login.setProperty("user", user);
        login.setProperty("password", password);
        DriverManager.setLoginTimeout(3);
        StringBuilder out = new StringBuilder();
        try (Connection db = DriverManager.getConnection(url, login); Statement statement = db.createStatement()) {
            db.setReadOnly(true);
            statement.setQueryTimeout(3);
            for (Query query : queries) {
                out.append(query.name()).append(":\n");
                try (ResultSet rows = statement.executeQuery(query.sql())) {
                    append(out, rows);
                } catch (SQLException e) {
                    out.append("  확인 불가 (").append(e.getClass().getSimpleName()).append(")\n");
                }
            }
        }
        return out.toString();
    }

    private static void append(StringBuilder out, ResultSet rows) throws SQLException {
        var meta = rows.getMetaData();
        int count = 0;
        while (rows.next() && count < 10) {
            count++;
            out.append(' ');
            for (int i = 1; i <= meta.getColumnCount(); i++) {
                String column = meta.getColumnLabel(i);
                String value = rows.getString(i);
                // SQL에 든 값은 모델에 보내지 않는다.
                if (column.toLowerCase().contains("query")) {
                    value = DbState.mask(value);
                }
                out.append(' ').append(column).append('=').append(value);
            }
            out.append('\n');
        }
        if (count == 0) {
            out.append("  없음\n");
        }
    }
}
