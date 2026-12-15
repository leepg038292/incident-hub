package io.incidenthub.verify;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;
import static org.junit.jupiter.api.Assumptions.assumeTrue;

/** Docker가 있을 때만 돈다. 격리가 실제로 되는지를 확인한다. */
class SandboxTest {

    @TempDir
    Path work;

    private static boolean docker() {
        try {
            return new ProcessBuilder("docker", "info").redirectErrorStream(true).start().waitFor() == 0;
        } catch (Exception e) {
            return false;
        }
    }

    @Test
    void 실행_단계는_바깥으로_못_나가고_빈_DB만_본다() throws Exception {
        assumeTrue(docker(), "Docker 없음");
        Files.writeString(work.resolve("secret.txt"), "hello");
        var spec = new Sandbox.Spec("mariadb:11",
                "echo prepare-ok",
                "cat /work/secret.txt; "
                        + "(timeout 3 bash -c 'echo > /dev/tcp/1.1.1.1/53' && echo OUTSIDE=reachable || echo OUTSIDE=blocked); "
                        + "for i in $(seq 1 60); do mariadb -h db -uroot -ppw -e 'select 42 as answer' 2>/dev/null && break; sleep 1; done; "
                        + "mariadb -h db -uroot -ppw -e 'show databases' 2>&1 | head -5; env | grep -c HUB_ || true",
                "mariadb:11", Map.of("MARIADB_ROOT_PASSWORD", "pw"), "", 240, "512m");

        var outcome = new Sandbox().run(work, spec);

        assertThat(outcome.reason()).isEmpty();
        assertThat(outcome.ran()).isTrue();
        assertThat(outcome.output()).contains("hello", "OUTSIDE=blocked", "answer", "42");
        assertThat(outcome.output()).doesNotContain("OUTSIDE=reachable");
    }

    @Test
    void 환경을_못_만들면_재현_실패와_구분한다() throws Exception {
        assumeTrue(docker(), "Docker 없음");
        var spec = new Sandbox.Spec("hub-no-such-image-xyz", "", "true", "", Map.of(), "", 30, "64m");

        var outcome = new Sandbox().run(work, spec);

        assertThat(outcome.ran()).isFalse();
    }
}
