package io.incidenthub.analysis;

import org.junit.jupiter.api.Test;

import java.util.List;
import java.util.regex.Pattern;

import static org.assertj.core.api.Assertions.assertThat;

/** DB 수집기가 읽는 조회가 읽기 전용이고, 반복 조회(N+1)를 볼 수 있는 조회를 갖췄는지 확인한다. */
class DbProbeQueriesTest {

    private static final Pattern WRITES = Pattern.compile("(?i)\\b(insert|update|delete|drop|alter|truncate|create|grant|kill)\\b");

    @Test
    void 조회는_모두_select이고_쓰기_문장이_없다() {
        for (List<Sql.Query> queries : List.of(MySqlConnector.QUERIES, PostgresConnector.QUERIES)) {
            for (Sql.Query q : queries) {
                assertThat(q.sql().strip().toLowerCase()).as(q.name()).startsWith("select");
                // for update 같은 잠금 문구나 쓰기 문장이 끼면 안 된다.
                assertThat(WRITES.matcher(q.sql()).find()).as(q.name()).isFalse();
            }
        }
    }

    @Test
    void 가장_많이_실행된_쿼리를_횟수순으로_읽는다() {
        assertThat(MySqlConnector.QUERIES).anySatisfy(q -> {
            assertThat(q.name()).startsWith("가장 많이 실행된 쿼리");
            assertThat(q.sql()).contains("order by count_star desc");
        });
        assertThat(PostgresConnector.QUERIES).anySatisfy(q -> {
            assertThat(q.name()).startsWith("가장 많이 실행된 쿼리");
            assertThat(q.sql()).contains("order by calls desc");
        });
    }
}
