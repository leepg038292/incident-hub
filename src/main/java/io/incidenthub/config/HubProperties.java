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
        @DefaultValue Map<String, Target> services) {

    public record Slack(@DefaultValue("https://slack.com/api") String baseUrl,
                        String botToken, String channel, String signingSecret,
                        @DefaultValue List<String> approvers) {

        public boolean enabled() {
            return botToken != null && !botToken.isBlank() && channel != null && !channel.isBlank();
        }
    }

    public record Target(String baseUrl, String token,
                         @DefaultValue("true") boolean recoverable,
                         @DefaultValue Map<String, IncidentType> types) {
    }

    public record IncidentType(@DefaultValue List<String> conditions,
                               @DefaultValue("1h") Duration lookback) {
    }
}
