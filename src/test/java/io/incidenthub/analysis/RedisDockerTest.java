package io.incidenthub.analysis;

import org.junit.jupiter.api.Test;

import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;

class RedisDockerTest {

    @Test
    void 못_받은_값은_0이_아니라_값_없음이다() {
        String text = RedisConnector.describe(RedisConnector.parse("# Memory\r\nused_memory_human:3M\r\nmaxmemory:0\r\n"));
        assertThat(text).contains("메모리 사용: 3M", "메모리 한도: 설정 없음", "접속 수: 값 없음");
    }

    @Test
    void 느린_명령에는_값과_번호를_남기지_않는다() {
        assertThat(RedisConnector.command(List.of("set", "session:12345", "secret-value"))).isEqualTo("SET session:*");
        assertThat(RedisConnector.command(List.of("auth", "pw"))).isEqualTo("AUTH");
        assertThat(RedisConnector.command(List.of("get", "refresh:abcdefghijklmnopqrstuvwxyz"))).isEqualTo("GET refresh:*");
    }

    @Test
    void 컨테이너_상태에_이름을_붙인다() {
        assertThat(DockerConnector.state("exited|2|true|137|2026-12-14T00:00:00Z|"))
                .isEqualTo("상태=exited 재시작=2회 메모리부족종료=true 종료코드=137 시작=2026-12-14T00:00:00Z");
    }
}
