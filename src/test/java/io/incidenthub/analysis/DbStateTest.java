package io.incidenthub.analysis;

import org.junit.jupiter.api.Test;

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
}
