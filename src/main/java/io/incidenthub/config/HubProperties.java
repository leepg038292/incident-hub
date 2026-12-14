package io.incidenthub.config;

import org.springframework.boot.context.properties.ConfigurationProperties;
import org.springframework.boot.context.properties.bind.DefaultValue;

import java.time.Duration;
import java.util.List;
import java.util.Map;

/** 서비스마다 다른 것은 모두 여기(설정)에 둔다. hub 코드는 특정 서비스를 알지 않는다. */
@ConfigurationProperties("hub")
public record HubProperties(
        String alertToken,
        String adminToken,
        @DefaultValue("5s") Duration retryDelay,
        @DefaultValue("60") int maxAttempts,
        @DefaultValue Slack slack,
        @DefaultValue Sentry sentry,
        @DefaultValue Ai ai,
        @DefaultValue Map<String, Target> services) {

    public record Slack(@DefaultValue("https://slack.com/api") String baseUrl,
                        String botToken, String channel, String signingSecret,
                        @DefaultValue List<String> approvers) {

        public boolean enabled() {
            return botToken != null && !botToken.isBlank() && channel != null && !channel.isBlank();
        }
    }

    /** provider가 비어 있으면 AI 요약을 하지 않는다. 지금은 claude-cli만 있다. */
    public record Ai(String provider, @DefaultValue("haiku") String model,
                     @DefaultValue("claude") String command, @DefaultValue("60s") Duration timeout,
                     @DefaultValue("false") boolean analysis, @DefaultValue("12") int maxCalls,
                     @DefaultValue("true") boolean logFlow,
                     @DefaultValue("true") boolean codeGraph) {
    }

    /** apiToken과 org가 있으면 스택트레이스를 가져온다. */
    public record Sentry(String clientSecret, String apiToken, String org,
                         @DefaultValue("https://sentry.io") String apiBase,
                         @DefaultValue List<Route> routes) {
    }

    /** Sentry 프로젝트(slug 또는 ID)의 알림을 어느 서비스의 어떤 장애 유형으로 볼지 */
    public record Route(String project, String contains, String service, String type) {
    }

    public record Target(String baseUrl, String token,
                         @DefaultValue("true") boolean recoverable,
                         @DefaultValue Map<String, IncidentType> types,
                         String repo, @DefaultValue("HEAD") String ref, String logFile,
                         Metrics metrics, Db db, Threads threads) {
    }

    /** Actuator의 threaddump 주소. appPackage로 시작하는 줄만 앱 코드로 본다. url이 비어 있으면 보지 않는다. */
    public record Threads(String url, String appPackage) {
    }

    /** 읽기 전용 계정. url이 비어 있으면 DB 상태를 보지 않는다. */
    public record Db(String url, String user, String password) {
    }

    /** url이 비어 있으면 지표를 보지 않는다. queries의 식은 서비스마다 다르므로 설정에 둔다. */
    public record Metrics(String url, Map<String, Query> queries) {
    }

    /**
     * 평소의 factor배와 평소+minChange 중 큰 값을 넘어야 변화로 본다.
     * 0~1 사이 비율은 평소가 0.5를 넘으면 2배가 될 수 없으므로 factor를 1로 둔다.
     */
    public record Query(String name, String expr, @DefaultValue("1") double minChange,
                        @DefaultValue("2") double factor) {
    }

    public record IncidentType(@DefaultValue List<String> conditions,
                               @DefaultValue("1h") Duration lookback) {
    }
}
