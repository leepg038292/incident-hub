package io.incidenthub.sentry;

import org.junit.jupiter.api.Test;
import tools.jackson.databind.json.JsonMapper;

import static org.assertj.core.api.Assertions.assertThat;

class SentryEventsTest {

    @Test
    void 터진_곳이_위에_오고_앱_코드는_소스가_붙는다() {
        var event = new JsonMapper().readTree("""
                {"release":{"version":"abc1234"},"tags":[{"key":"traceId","value":"req-12345678"}],
                 "entries":[{"type":"exception","data":{"values":[{"type":"ArithmeticException","value":"Non-terminating",
                   "stacktrace":{"frames":[
                     {"module":"a.Worker","function":"run","filename":"Worker.java","lineNo":10,"inApp":false,"context":[]},
                     {"module":"a.Stat","function":"avg","filename":"Stat.java","lineNo":3,"inApp":true,
                      "context":[[2,"class Stat {"],[3,"return sum.divide(distance);"]]}]}}]}}]}""");

        var trace = SentryEvents.format(event);

        assertThat(trace.text()).containsSubsequence("ArithmeticException: Non-terminating", "at a.Stat.avg(Stat.java:3)",
                "3 > return sum.divide", "at a.Worker.run(Worker.java:10)");
        assertThat(trace.traceId()).isEqualTo("req-12345678");
        assertThat(trace.release()).isEqualTo("abc1234");
    }

    @Test
    void 라이브러리_줄이_많아도_원인_예외의_앱_코드는_남는다() {
        var frames = new StringBuilder();
        // Sentry는 바깥 호출부터 담는다. 앱 코드 뒤(터진 곳 쪽)에 라이브러리 40줄.
        frames.append("""
                {"module":"a.Stat","function":"avg","filename":"Stat.java","lineNo":3,"inApp":true}""");
        for (int i = 0; i < 40; i++) {
            frames.append("""
                    ,{"module":"lib.Driver","function":"f%d","filename":"Driver.java","lineNo":1,"inApp":false}""".formatted(i));
        }
        var event = new JsonMapper().readTree("""
                {"entries":[{"type":"exception","data":{"values":[{"type":"SQLError","value":"x",
                 "stacktrace":{"frames":[%s]}}]}}]}""".formatted(frames));

        var text = SentryEvents.format(event).text();

        assertThat(text).containsSubsequence("at lib.Driver.f39", "at lib.Driver.f35", "35줄 생략", "at a.Stat.avg");
        assertThat(text).doesNotContain("lib.Driver.f34(");
    }
}
