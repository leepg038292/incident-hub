package io.incidenthub.analysis;

import io.incidenthub.connector.Settings;
import org.springframework.boot.autoconfigure.condition.ConditionalOnClass;
import org.springframework.core.annotation.Order;
import org.springframework.stereotype.Component;
import java.sql.SQLException;
import java.util.List;

@Component
// 빌드에서 라이브러리를 빼면 등록하지 않는다.
@ConditionalOnClass(name = "com.mysql.cj.jdbc.Driver")
@Order(24)
class MySqlConnector extends Probe {

    @Override
    public String id() {
        return "mysql";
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
        return "MySQL 상태";
    }

    static final List<Sql.Query> QUERIES = List.of(
            new Sql.Query("접속 수와 한도", """
                    select (select count(*) from information_schema.processlist) connections, @@max_connections max_connections"""),
            new Sql.Query("잠금을 기다리는 트랜잭션", """
                    select r.trx_mysql_thread_id waiting, b.trx_mysql_thread_id blocker, timestampdiff(second, r.trx_wait_started, now()) waited_seconds, r.trx_query waiting_query, b.trx_query blocker_query from performance_schema.data_lock_waits w join information_schema.innodb_trx r on r.trx_id = w.requesting_engine_transaction_id join information_schema.innodb_trx b on b.trx_id = w.blocking_engine_transaction_id limit 10"""),
            new Sql.Query("5초 넘게 도는 쿼리", """
                    select id, time seconds, state, info query from information_schema.processlist where command = 'Query' and time >= 5 order by time desc limit 5"""),
            new Sql.Query("평균이 느린 쿼리(누적)", """
                    select count_star calls, round(avg_timer_wait / 1000000000) avg_ms, digest_text query from performance_schema.events_statements_summary_by_digest where schema_name not in ('performance_schema', 'information_schema', 'mysql', 'sys') order by avg_timer_wait desc limit 5"""),
            // 같은 SELECT 하나가 압도적으로 많으면 반복 조회(N+1)를 의심할 근거가 된다. 누적이라 서버를 켠 뒤 전체 값이다.
            new Sql.Query("가장 많이 실행된 쿼리(누적)", """
                    select count_star calls, round(avg_timer_wait / 1000000000) avg_ms, digest_text query from performance_schema.events_statements_summary_by_digest where schema_name not in ('performance_schema', 'information_schema', 'mysql', 'sys') order by count_star desc limit 5"""));

    @Override
    String read(Settings settings) throws SQLException {
        return Sql.run(settings.get("url"), settings.get("user"), settings.get("password"), QUERIES);
    }
}
