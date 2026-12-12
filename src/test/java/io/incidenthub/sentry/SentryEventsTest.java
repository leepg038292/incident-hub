package io.incidenthub.sentry;

import org.junit.jupiter.api.Test;
import tools.jackson.databind.json.JsonMapper;

import static org.assertj.core.api.Assertions.assertThat;

class SentryEventsTest {

    @Test
    void 터진_곳이_위에_오고_앱_코드는_소스가_붙는다() {
        var event = new JsonMapper().readTree("""
                {"release":{"version":"abc1234"},"tags":[{"key":"requestId","value":"req-12345678"}],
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
}
