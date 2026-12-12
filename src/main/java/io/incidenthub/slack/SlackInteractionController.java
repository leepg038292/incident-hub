package io.incidenthub.slack;

import io.incidenthub.config.HubProperties;
import io.incidenthub.config.Tokens;
import io.incidenthub.incident.IncidentService;
import org.springframework.http.HttpStatus;
import org.springframework.web.bind.annotation.*;
import org.springframework.web.server.ResponseStatusException;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

import javax.crypto.Mac;
import javax.crypto.spec.SecretKeySpec;
import java.net.URLDecoder;
import java.nio.charset.StandardCharsets;
import java.security.GeneralSecurityException;
import java.time.Instant;
import java.util.HexFormat;

/** Slack 버튼. 서명을 확인한 뒤, 승인 권한이 있는 사용자의 클릭만 받는다. */
@RestController
public class SlackInteractionController {

    private final IncidentService incidents;
    private final HubProperties properties;
    private final JsonMapper jsonMapper;

    public SlackInteractionController(IncidentService incidents, HubProperties properties, JsonMapper jsonMapper) {
        this.incidents = incidents;
        this.properties = properties;
        this.jsonMapper = jsonMapper;
    }

    @PostMapping("/slack/interactions")
    public void interact(@RequestHeader(value = "X-Slack-Request-Timestamp", required = false) String timestamp,
                         @RequestHeader(value = "X-Slack-Signature", required = false) String signature,
                         @RequestBody String body) {
        verify(timestamp, signature, body);
        if (!body.startsWith("payload=")) {
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST);
        }
        JsonNode payload = jsonMapper.readTree(URLDecoder.decode(body.substring(8), StandardCharsets.UTF_8));
        String user = payload.path("user").path("id").asString("");
        for (JsonNode action : payload.path("actions")) {
            if (!"approve_recover".equals(action.path("action_id").asString(""))) {
                continue;
            }
            String[] value = action.path("value").asString("").split(":");
            long id = Long.parseLong(value[0]);
            int version = Integer.parseInt(value[1]);
            if (!properties.slack().approvers().contains(user)) {
                incidents.note(id, "slack:" + user, "승인 권한이 없는 사용자의 시도");
            } else if (!incidents.approve(id, version, "slack:" + user)) {
                incidents.note(id, "slack:" + user, "이미 처리됐거나 목록이 바뀌어 승인되지 않음");
            }
        }
    }

    private void verify(String timestamp, String signature, String body) {
        String secret = properties.slack().signingSecret();
        if (secret == null || secret.isBlank() || timestamp == null || signature == null
                || !timestamp.matches("\\d{1,12}")
                || Math.abs(Instant.now().getEpochSecond() - Long.parseLong(timestamp)) > 300
                || !Tokens.matches(signature, sign(secret, "v0:" + timestamp + ":" + body))) {
            throw new ResponseStatusException(HttpStatus.UNAUTHORIZED);
        }
    }

    static String sign(String secret, String base) {
        try {
            Mac mac = Mac.getInstance("HmacSHA256");
            mac.init(new SecretKeySpec(secret.getBytes(StandardCharsets.UTF_8), "HmacSHA256"));
            return "v0=" + HexFormat.of().formatHex(mac.doFinal(base.getBytes(StandardCharsets.UTF_8)));
        } catch (GeneralSecurityException e) {
            throw new IllegalStateException(e);
        }
    }
}
