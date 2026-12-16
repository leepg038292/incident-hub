package io.incidenthub.analysis;

import io.incidenthub.connector.Settings;
import org.springframework.boot.autoconfigure.condition.ConditionalOnClass;
import org.springframework.core.annotation.Order;
import org.springframework.stereotype.Component;
import java.sql.SQLException;
import java.util.List;

@Component
// 빌드에서 라이브러리를 빼면 등록하지 않는다.
@ConditionalOnClass(name = "org.postgresql.Driver")
@Order(23)
class PostgresConnector extends Probe {

    @Override
    public String id() {
        return "postgres";
    }

    @Override
    public List<String> requiredSettings() {
        return List.of("url");
    }

    @Override
    public String source() {
        return "db";
    }

    @Override
    public String category() {
        return "DB";
    }

    @Override
    String title() {
        return "PostgreSQL 상태";
    }

    static final List<Sql.Query> QUERIES = List.of(
            new Sql.Query("접속 상태별 수", """
                    select coalesce(state, 'background') state, count(*) from pg_stat_activity group by 1 order by 2 desc"""),
            new Sql.Query("접속 한도", """
                    select current_setting('max_connections')"""),
            new Sql.Query("잠금을 기다리는 접속", """
                    select a.pid, b.pid blocker, extract(epoch from now() - a.query_start)::int waited_seconds, a.query, b.state blocker_state, b.query blocker_query from pg_stat_activity a join lateral unnest(pg_blocking_pids(a.pid)) p(pid) on true join pg_stat_activity b on b.pid = p.pid limit 10"""),
            new Sql.Query("5초 넘게 도는 쿼리", """
                    select pid, extract(epoch from now() - query_start)::int seconds, state, query from pg_stat_activity where state <> 'idle' and pid <> pg_backend_pid() and query_start < now() - interval '5 seconds' order by query_start limit 5"""),
            new Sql.Query("평균이 느린 쿼리(누적, pg_stat_statements 확장 필요)", """
                    select calls, round(mean_exec_time) avg_ms, query from pg_stat_statements order by mean_exec_time desc limit 5"""),
            // 같은 SELECT 하나가 압도적으로 많으면 반복 조회(N+1)를 의심할 근거가 된다. 누적이라 통계를 비운 뒤 전체 값이다.
            new Sql.Query("가장 많이 실행된 쿼리(누적, pg_stat_statements 확장 필요)", """
                    select calls, round(mean_exec_time) avg_ms, query from pg_stat_statements order by calls desc limit 5"""),
            new Sql.Query("데드락 누적", """
                    select datname, deadlocks from pg_stat_database where deadlocks > 0"""));

    @Override
    String read(Settings settings) throws SQLException {
        return Sql.run(settings.get("url"), settings.get("user"), settings.get("password"), QUERIES);
    }
}
