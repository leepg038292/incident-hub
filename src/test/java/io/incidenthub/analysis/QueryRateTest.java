package io.incidenthub.analysis;

import org.junit.jupiter.api.Test;

import java.time.Instant;

import static org.assertj.core.api.Assertions.assertThat;

class QueryRateTest {

    private static final Instant T0 = Instant.parse("2026-12-16T00:00:00Z");

    @Test
    void 알림_직전이_평소보다_늘면_두_값을_나란히_적는다() {
        QueryRate rate = new QueryRate();
        // 평소 초당 10회로 5분, 마지막 1분은 초당 200회
        for (int s = 0; s <= 240; s += 5) {
            rate.add("svc", T0.plusSeconds(s), s * 10L);
        }
        for (int s = 245; s <= 300; s += 5) {
            rate.add("svc", T0.plusSeconds(s), 2400 + (s - 240) * 200L);
        }
        String text = rate.describe("svc", T0.plusSeconds(300));
        assertThat(text).contains("알림 직전 60초: 초당 200.0회").contains("그 전: 초당 10.0회");
        assertThat(text).contains("가릴 수 없다");
    }

    @Test
    void 표본이_모자라면_비교하지_않는다() {
        QueryRate rate = new QueryRate();
        rate.add("svc", T0, 0);
        rate.add("svc", T0.plusSeconds(10), 100);
        assertThat(rate.describe("svc", T0.plusSeconds(15))).contains("비교 불가");
    }

    @Test
    void 서버를_다시_켜서_카운터가_줄면_이전_기록을_버린다() {
        QueryRate rate = new QueryRate();
        for (int s = 0; s <= 120; s += 5) {
            rate.add("svc", T0.plusSeconds(s), 100_000L + s * 10L);
        }
        rate.add("svc", T0.plusSeconds(125), 5);
        assertThat(rate.describe("svc", T0.plusSeconds(125))).contains("비교 불가");
    }

    @Test
    void 기록이_없으면_빈_글이다() {
        assertThat(new QueryRate().describe("none", T0)).isEmpty();
    }
}
