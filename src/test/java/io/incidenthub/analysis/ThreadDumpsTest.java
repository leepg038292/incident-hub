package io.incidenthub.analysis;

import org.junit.jupiter.api.Test;
import tools.jackson.databind.json.JsonMapper;

import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;

class ThreadDumpsTest {

    @Test
    void 막힌_스레드를_묶고_잠금을_쥔_쪽의_코드를_보여준다() {
        var threads = new JsonMapper().readTree("""
                [{"threadId":1,"threadName":"exec-1","threadState":"TIMED_WAITING","stackTrace":[
                    {"className":"java.lang.Thread","methodName":"sleep","fileName":"Thread.java","lineNumber":1},
                    {"className":"a.Cache","methodName":"reload","fileName":"Cache.java","lineNumber":20}]},
                 {"threadId":2,"threadName":"exec-2","threadState":"BLOCKED","lockOwnerId":1,"stackTrace":[
                    {"className":"a.Cache","methodName":"get","fileName":"Cache.java","lineNumber":12}]},
                 {"threadId":3,"threadName":"exec-3","threadState":"BLOCKED","lockOwnerId":1,"stackTrace":[
                    {"className":"a.Cache","methodName":"get","fileName":"Cache.java","lineNumber":12}]},
                 {"threadId":4,"threadName":"idle","threadState":"WAITING","stackTrace":[
                    {"className":"java.lang.Object","methodName":"wait","fileName":"Object.java","lineNumber":1}]}]""");

        var text = ThreadDumps.summarize(List.of(threads, threads, threads), "a.");

        assertThat(text).contains("최대 2개, 3번 중 3번 관찰: BLOCKED", "at a.Cache.get(Cache.java:12)",
                "이 잠금을 쥔 스레드 exec-1: TIMED_WAITING, 지금 위치 java.lang.Thread.sleep", "at a.Cache.reload(Cache.java:20)")
                .doesNotContain("idle", "Object.wait");
    }

    @Test
    void 읽지_못하면_확인_불가다() {
        assertThat(ThreadDumps.describe("http://127.0.0.1:1/actuator/threaddump", "a.")).contains("확인 불가");
    }

    @org.junit.jupiter.api.Test
    @org.junit.jupiter.api.Timeout(20)
    void 응답하지_않는_앱은_기다리다_확인_불가로_둔다() throws Exception {
        try (var silent = new java.net.ServerSocket(0)) {
            String text = ThreadDumps.describe("http://localhost:" + silent.getLocalPort() + "/t", "com.x");

            org.assertj.core.api.Assertions.assertThat(text).contains("확인 불가");
        }
    }
}
