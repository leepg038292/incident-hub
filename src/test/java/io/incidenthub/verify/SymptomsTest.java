package io.incidenthub.verify;

import org.junit.jupiter.api.Test;

import static org.assertj.core.api.Assertions.assertThat;

class SymptomsTest {

    private static final String INCIDENT = """
            org.springframework.dao.CannotAcquireLockException: could not execute statement
            Caused by: java.sql.SQLTransactionRollbackException: (conn=9) Deadlock found when trying to get lock; try restarting transaction
            Caused by: java.sql.SQLException: Deadlock found, error code 1213, SQLState 40001""";

    @Test
    void 오류_번호가_모두_재현에서_나오면_같은_증상이다() {
        assertThat(Symptoms.matches(INCIDENT, "ERROR 1213 (40001): Deadlock found when trying to get lock")).isTrue();
    }

    @Test
    void 번호가_하나라도_다르면_다른_증상이다() {
        assertThat(Symptoms.matches(INCIDENT, "ERROR 1205 (HY000): Lock wait timeout exceeded")).isFalse();
    }

    @Test
    void 흔한_예외_이름만_같은_것은_같다고_하지_않는다() {
        assertThat(Symptoms.matches("java.lang.RuntimeException: boom", "java.lang.RuntimeException: other")).isFalse();
    }

    @Test
    void 번호가_없으면_고유한_예외_이름이_겹쳐야_한다() {
        String incident = "java.lang.ClassCastException: class A cannot be cast to class B";
        assertThat(Symptoms.matches(incident, "Caused by: java.lang.ClassCastException: X")).isTrue();
        assertThat(Symptoms.matches(incident, "java.lang.NullPointerException")).isFalse();
    }

    @Test
    void 비교할_것이_없으면_같다고_하지_않는다() {
        assertThat(Symptoms.matches("응답이 느림", "응답이 느림")).isFalse();
    }

    @Test
    void errorCode_errno_같은_붙여_쓴_표기도_오류_번호로_읽는다() {
        assertThat(Symptoms.matches("SQL Error: 1213, SQLState: 40001", "java.sql.SQLException errorCode=1213")).isTrue();
        assertThat(Symptoms.matches("Error: 1213-40001: Deadlock found", "vendorCode: 1213 Deadlock found")).isTrue();
        assertThat(Symptoms.matches("Error: 1213-40001: Deadlock found", "errorCode=1205")).isFalse();
    }

    @Test
    void 같은_오류_번호라도_다른_테이블이면_같은_증상이_아니다() {
        String incident = "ERROR 1213 (40001): Deadlock found when trying to get lock on table `crews`";
        assertThat(Symptoms.matches(incident, "Error: 1213-40001: Deadlock found ... table `orders`")).isFalse();
        assertThat(Symptoms.matches(incident, "Error: 1213-40001: Deadlock found ... table `crews`")).isTrue();
        // 장애 쪽에 테이블 이름이 없으면 번호만 비교한다
        assertThat(Symptoms.matches("ERROR 1213: Deadlock found", "Error: 1213 Deadlock found table `orders`")).isTrue();
    }

    @Test
    void DB_종류가_달라도_데드락_증상은_같게_읽는다() {
        assertThat(Symptoms.matches("ERROR: deadlock detected\n  Detail: Process 12 waits for ShareLock",
                "org.postgresql.util.PSQLException: ERROR: deadlock detected")).isTrue();
        assertThat(Symptoms.matches("Transaction (Process ID 55) was deadlocked on lock resources and has been chosen as the deadlock victim",
                "was deadlocked on lock resources ... deadlock victim")).isTrue();
        assertThat(Symptoms.matches("ERROR: deadlock detected", "Lock wait timeout exceeded")).isFalse();
    }
}
