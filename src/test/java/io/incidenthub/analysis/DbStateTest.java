package io.incidenthub.analysis;

import org.junit.jupiter.api.Test;

import java.time.Instant;
import java.time.LocalDateTime;
import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;

class DbStateTest {

    @Test
    void SQL에_든_값은_지운다() {
        assertThat(DbState.mask("update users set name = 'it\\'s me', phone=\"010\" where id = 42 and v2 = 1.5"))
                .isEqualTo("update users set name = ?, phone=? where id = ? and v2 = ?");
    }

    @Test
    void 연결에_실패하면_0건이_아니라_확인_불가다() {
        assertThat(DbState.describe("jdbc:mariadb://127.0.0.1:1/none", "u", "p"))
                .contains("확인 불가").doesNotContain("0개");
        assertThat(DbState.describe("", null, null)).isEmpty();
    }

    @Test
    void 알림_전에_풀린_잠금도_최근_10분_기록에_남는다() {
        var history = new DbHistory();
        var start = Instant.parse("2026-01-01T00:00:00Z");
        history.add("svc", start, List.of(new DbState.Seen(start, "7", "막고 있는 세션 7\n", 2)), false);
        history.add("svc", start.plusSeconds(60), List.of(), false);

        assertThat(history.describe("svc", start.plusSeconds(60))).contains("막고 있는 세션 7", "최대 2개", "알림 전에 끝남");
        assertThat(history.describe("svc", start.plusSeconds(5))).contains("반복이 아님");
        assertThat(history.describe("svc", start.plusSeconds(900))).contains("본 잠금 대기 없음").doesNotContain("세션 7");
    }

    @Test
    void 최근_데드락의_SQL을_값을_지우고_옮긴다() {
        String status = """
                ------------------------
                LATEST DETECTED DEADLOCK
                ------------------------
                2026-12-13 16:00:00 0x7f
                *** (1) TRANSACTION:
                TRANSACTION 10, ACTIVE 1 sec
                MariaDB thread id 5, query id 9 localhost root Updating
                update t set v = 'secret' where id = 2
                *** (2) TRANSACTION:
                MariaDB thread id 6, query id 11 localhost root Updating
                update t set v = 'x' where id = 1
                *** WE ROLL BACK TRANSACTION (2)
                ------------
                TRANSACTIONS
                """;
        var now = LocalDateTime.parse("2026-12-13T16:05:00");

        assertThat(DbState.latestDeadlock(status, now))
                .contains("update t set v = ? where id = ?", "2번째 트랜잭션을 되돌림").doesNotContain("secret");
        assertThat(DbState.latestDeadlock(status, now.plusDays(3))).isEmpty();
    }

    @Test
    void 데드락의_잠금_순환을_레코드_위치로_알려준다() {
        // 실제 MariaDB 11에서 크루 두 행을 반대 순서로 갱신해 얻은 출력이다.
        String status = """
------------------------
LATEST DETECTED DEADLOCK
------------------------
2026-12-15 11:07:36 0x7f44200c26c0
*** (1) TRANSACTION:
TRANSACTION 25, ACTIVE 3 sec starting index read
mysql tables in use 1, locked 1
LOCK WAIT 3 lock struct(s), heap size 1120, 2 row lock(s), undo log entries 1
MariaDB thread id 5, OS thread handle 139930572170944, query id 11 localhost root Updating
update crews set last_run_at=now() where id=1
*** WAITING FOR THIS LOCK TO BE GRANTED:
RECORD LOCKS space id 8 page no 3 n bits 320 index PRIMARY of table `shop`.`crews` trx id 25 lock_mode X locks rec but not gap waiting
Record lock, heap no 6 PHYSICAL RECORD: n_fields 4; compact format; info bits 0
 0: len 8; hex 8000000000000001; asc         ;;
 1: len 6; hex 000000000018; asc       ;;
 2: len 7; hex 060000002e0110; asc     .  ;;
 3: len 5; hex 99bb9eb1e0; asc      ;;

*** CONFLICTING WITH:
RECORD LOCKS space id 8 page no 3 n bits 320 index PRIMARY of table `shop`.`crews` trx id 24 lock_mode X locks rec but not gap
Record lock, heap no 6 PHYSICAL RECORD: n_fields 4; compact format; info bits 0
 0: len 8; hex 8000000000000001; asc         ;;
 1: len 6; hex 000000000018; asc       ;;
 2: len 7; hex 060000002e0110; asc     .  ;;
 3: len 5; hex 99bb9eb1e0; asc      ;;


*** (2) TRANSACTION:
TRANSACTION 24, ACTIVE 4 sec starting index read
mysql tables in use 1, locked 1
LOCK WAIT 3 lock struct(s), heap size 1120, 2 row lock(s), undo log entries 1
MariaDB thread id 4, OS thread handle 139930572478144, query id 10 localhost root Updating
update crews set last_run_at=now() where id=2
*** WAITING FOR THIS LOCK TO BE GRANTED:
RECORD LOCKS space id 8 page no 3 n bits 320 index PRIMARY of table `shop`.`crews` trx id 24 lock_mode X locks rec but not gap waiting
Record lock, heap no 7 PHYSICAL RECORD: n_fields 4; compact format; info bits 0
 0: len 8; hex 8000000000000002; asc         ;;
 1: len 6; hex 000000000019; asc       ;;
 2: len 7; hex 070000002e0110; asc     .  ;;
 3: len 5; hex 99bb9eb1e1; asc      ;;

*** CONFLICTING WITH:
RECORD LOCKS space id 8 page no 3 n bits 320 index PRIMARY of table `shop`.`crews` trx id 25 lock_mode X locks rec but not gap
Record lock, heap no 7 PHYSICAL RECORD: n_fields 4; compact format; info bits 0
 0: len 8; hex 8000000000000002; asc         ;;
 1: len 6; hex 000000000019; asc       ;;
 2: len 7; hex 070000002e0110; asc     .  ;;
 3: len 5; hex 99bb9eb1e1; asc      ;;

*** WE ROLL BACK TRANSACTION (1)
------------
TRANSACTIONS
""";
        var now = LocalDateTime.parse("2026-12-15T11:10:00");

        String text = DbState.latestDeadlock(status, now);

        assertThat(text).contains("트랜잭션 1", "트랜잭션 2", "`shop`.`crews` PRIMARY", "그 잠금을 쥔 쪽: 트랜잭션 2",
                "그 잠금을 쥔 쪽: 트랜잭션 1", "같은 테이블의 서로 다른 레코드를 반대 순서로 잠근 순환", "1번째 트랜잭션을 되돌림");
        assertThat(text).doesNotContain("8000000000000001").doesNotContain("hex");
    }
}
