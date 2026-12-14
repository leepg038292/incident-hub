package io.incidenthub.analysis;

import io.incidenthub.config.HubProperties;
import org.junit.jupiter.api.Test;

import java.time.Instant;
import java.util.ArrayList;
import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;

class MetricsTest {

    private final HubProperties.Query query = new HubProperties.Query("요청", "up", 1, 2);
    private final Instant end = Instant.parse("2026-12-13T03:00:00Z");

    private List<Metrics.Point> series(double before, double after) {
        List<Metrics.Point> points = new ArrayList<>();
        for (int s = 1800; s >= 0; s -= 15) {
            points.add(new Metrics.Point(end.minusSeconds(s), s > 120 ? before : after));
        }
        return points;
    }

    @Test
    void 평소보다_오른_때와_그대로인_때를_구분한다() {
        assertThat(Metrics.sentence(query, series(1, 40), end)).contains("평소 1,").contains("부터 올라 최대 40");
        assertThat(Metrics.sentence(query, series(1, 1.5), end)).isEqualTo("평소 수준 (평소 1, 최근 최대 1.5)");
    }

    @Test
    void 값이_없으면_0이_아니라_없다고_한다() {
        assertThat(Metrics.sentence(query, List.of(), end)).isEqualTo("값 없음");
        assertThat(Metrics.sentence(query, List.of(new Metrics.Point(end, 3)), end)).startsWith("평소 값이 모자람");
    }

    @Test
    void 비율은_2배가_될_수_없어도_오른_것을_잡는다() {
        var ratio = new HubProperties.Query("CPU", "cpu", 0.3, 1);

        assertThat(Metrics.sentence(ratio, series(0.6, 0.98), end)).contains("부터 올라 최대 0.98");
        assertThat(Metrics.sentence(ratio, series(0.6, 0.7), end)).startsWith("평소 수준");
    }
}
