package io.incidenthub.analysis;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;

import static org.assertj.core.api.Assertions.assertThat;

class LogFlowTest {

    private static final String T = "0123456789abcdef0123456789abcdef";

    @Test
    void 요청의_흐름과_같은_대상의_다른_요청과_에러_건수를_정리한다(@TempDir Path dir) throws IOException {
        Path log = Files.writeString(dir.resolve("app.log"), String.join("\n",
                "01:00:00.000  WARN [] [main] a.Old : 오래전 경고",
                "02:00:00.000 -DEBUG [%s,aaaaaaaaaaaaaaaa] [exec-1] a.Filter : POST /run".formatted(T),
                "02:00:01.000 - WARN [%s,bbbbbbbbbbbbbbbb] [async-1] a.Worker : 실패, 재시도 (jobId=7)".formatted(T),
                "java.lang.IllegalStateException: 저장소가 잠깐 없음",
                "\tat a.Worker.run(Worker.java:1)",
                "02:00:05.000 - INFO [ffffffffffffffffffffffffffffffff,cccccccccccccccc] [exec-2] a.Group : 삭제. groupId: 4",
                "02:00:30.000  WARN [%s,dddddddddddddddd] [sched] a.Worker : 실패, 재시도 (jobId=7)".formatted(T),
                "java.lang.IllegalStateException: 저장소가 잠깐 없음",
                "02:01:00.000 ERROR [%s,eeeeeeeeeeeeeeee] [sched] a.Worker : 최종 실패 (jobId=7): groupId: 4 없음".formatted(T)));

        String flow = LogFlow.of(log, T, "ERROR 최종 실패 (jobId=7): 없음 groupId: 4");

        assertThat(flow).contains("02:00:00.000 DEBUG a.Filter : POST /run");
        assertThat(flow).contains("저장소가 잠깐 없음").contains("(×2, 마지막 02:00:30.000)");
        assertThat(flow).contains("02:00:05.000 INFO a.Group : 삭제. groupId: 4");
        assertThat(flow).contains("1건, 처음 02:01:00.000: ERROR");
        assertThat(flow).doesNotContain("오래전 경고");
    }
}
