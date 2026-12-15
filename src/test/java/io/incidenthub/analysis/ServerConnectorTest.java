package io.incidenthub.analysis;

import org.junit.jupiter.api.Test;

import static org.assertj.core.api.Assertions.assertThat;

class ServerConnectorTest {

    @Test
    void ps_출력에서_위쪽_프로세스를_이름만_골라_적는다() {
        String ps = """
                  PID %CPU %MEM COMMAND
                 4121 98.5  1.2 /usr/bin/ffmpeg
                  901  3.0 12.5 java
                    1  0.0  0.1 systemd
                """;

        String text = ServerConnector.format(ps, 2);

        assertThat(text).contains("ffmpeg (pid 4121) CPU 98.5%, 메모리 1.2%", "java (pid 901)")
                .doesNotContain("systemd").doesNotContain("/usr/bin");
    }
}
