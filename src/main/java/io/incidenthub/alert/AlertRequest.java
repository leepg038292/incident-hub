package io.incidenthub.alert;

import java.time.Instant;
import java.util.Map;

public record AlertRequest(String service, String type, String dedupKey, Instant occurredAt,
                           String message, Map<String, String> conditions) {
}
