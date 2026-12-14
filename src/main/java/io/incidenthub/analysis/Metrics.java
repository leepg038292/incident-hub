package io.incidenthub.analysis;

import io.incidenthub.config.HubProperties;
import org.springframework.web.client.RestClient;
import tools.jackson.databind.JsonNode;

import java.net.URI;
import java.net.URLEncoder;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneId;
import java.time.format.DateTimeFormatter;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;

/**
 * Prometheus의 값을 "평소 얼마, 언제부터 올라 최대 얼마" 문장으로 바꾼다. 모델에게 숫자 목록을 주지 않는다.
 * 값을 못 구한 것은 0이 아니라 "값 없음"이다.
 */
final class Metrics {

    private static final Duration WHOLE = Duration.ofMinutes(30);
    private static final Duration RECENT = Duration.ofMinutes(5);
    private static final Duration STEP = Duration.ofSeconds(15);
    /** 평소를 말하려면 필요한 최소 점 수 (2분) */
    private static final int MIN_BASELINE = 8;
    private static final DateTimeFormatter TIME = DateTimeFormatter.ofPattern("HH:mm:ss").withZone(ZoneId.systemDefault());

    record Point(Instant at, double value) {
    }

    private Metrics() {
    }

    static String describe(HubProperties.Metrics config, Instant alertAt) {
        return describe(config, alertAt, Http.client());
    }

    static String describe(HubProperties.Metrics config, Instant alertAt, RestClient http) {
        if (config == null || config.url() == null || config.url().isBlank() || config.queries() == null) {
            return "";
        }
        RestClient client = http;
        StringBuilder out = new StringBuilder("[지표 — 알림 시각 ").append(TIME.format(alertAt))
                .append(" 기준. 평소는 최근 5분을 뺀 앞 25분의 중앙값]\n")
                .append("('부터 올라'의 시각은 평균 구간과 15초 간격 때문에 실제 시작보다 1분쯤 늦을 수 있다. "
                        + "로그의 첫 에러와 1분 안쪽 차이로는 어느 쪽이 먼저인지 판단하지 않는다)\n");
        config.queries().forEach((key, query) -> {
            if (query.expr() == null || query.expr().isBlank()) {
                return; // 식을 비우면 그 지표는 보지 않는다.
            }
            String line;
            try {
                line = sentence(query, fetch(client, config.url(), query.expr(), alertAt), alertAt);
            } catch (RuntimeException e) {
                line = "값 없음 (조회 실패)";
            }
            out.append(query.name()).append(": ").append(line).append('\n');
        });
        return out.toString();
    }

    private static List<Point> fetch(RestClient client, String url, String expr, Instant end) {
        URI uri = URI.create(url + "/api/v1/query_range?query=" + URLEncoder.encode(expr, StandardCharsets.UTF_8)
                + "&start=" + end.minus(WHOLE).getEpochSecond() + "&end=" + end.getEpochSecond()
                + "&step=" + STEP.toSeconds());
        JsonNode body = client.get().uri(uri).retrieve().body(JsonNode.class);
        List<Point> points = new ArrayList<>();
        if (body != null) {
            // 식을 합계로 쓰므로 계열은 하나다.
            for (JsonNode pair : body.path("data").path("result").path(0).path("values")) {
                double value = Double.parseDouble(pair.path(1).asString("NaN"));
                if (Double.isFinite(value)) {
                    points.add(new Point(Instant.ofEpochSecond(pair.path(0).asLong()), value));
                }
            }
        }
        return points;
    }

    static String sentence(HubProperties.Query query, List<Point> points, Instant end) {
        Instant boundary = end.minus(RECENT);
        double[] before = points.stream().filter(p -> p.at().isBefore(boundary)).mapToDouble(Point::value).sorted().toArray();
        List<Point> recent = points.stream().filter(p -> !p.at().isBefore(boundary)).toList();
        if (recent.isEmpty()) {
            return "값 없음";
        }
        double max = recent.stream().mapToDouble(Point::value).max().orElse(0);
        if (before.length < MIN_BASELINE) {
            return "평소 값이 모자람 (최근 최대 " + number(max) + ")";
        }
        double usual = before[before.length / 2];
        double limit = Math.max(usual * query.factor(), usual + query.minChange());
        return recent.stream().filter(p -> p.value() >= limit).findFirst()
                .map(first -> "평소 " + number(usual) + ", " + TIME.format(first.at()) + "부터 올라 최대 " + number(max))
                .orElse("평소 수준 (평소 " + number(usual) + ", 최근 최대 " + number(max) + ")");
    }

    private static String number(double value) {
        String text = String.format("%.3f", value);
        return text.contains(".") ? text.replaceAll("0+$", "").replaceAll("\\.$", "") : text;
    }
}
