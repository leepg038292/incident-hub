package io.incidenthub.incident;

import org.junit.jupiter.api.Test;

import static org.assertj.core.api.Assertions.assertThat;

class MaskerTest {

    @Test
    void 따옴표로_감싼_이름의_비밀값을_가린다() {
        assertThat(Masker.mask("{\"password\":\"p@ss w\\\"rd\", \"accessToken\": \"abc.def\", \"name\":\"kim\"}", 500))
                .isEqualTo("{\"password\":\"[masked]\", \"accessToken\": \"[masked]\", \"name\":\"kim\"}");
    }
}
