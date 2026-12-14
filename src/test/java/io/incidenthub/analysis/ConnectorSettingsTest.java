package io.incidenthub.analysis;

import org.junit.jupiter.api.Test;

import static org.assertj.core.api.Assertions.assertThat;

class ConnectorSettingsTest {

    @Test
    void DB는_주소만_있으면_켜진다() {
        // 계정 없이 저장해 둔 결과(file:)를 읽는 재생이 꺼지면 안 된다.
        assertThat(new MariaDbConnector().requiredSettings()).containsExactly("url");
    }
}
