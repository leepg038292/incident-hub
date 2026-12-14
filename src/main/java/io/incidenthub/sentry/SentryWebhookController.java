package io.incidenthub.sentry;

import io.incidenthub.alert.AlertRequest;
import io.incidenthub.config.HubProperties;
import io.incidenthub.config.Tokens;
import io.incidenthub.incident.IncidentService;
import jakarta.servlet.http.HttpServletRequest;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import io.incidenthub.connector.Connectors;
import org.springframework.http.HttpStatus;
import org.springframework.web.bind.annotation.*;
import org.springframework.web.server.ResponseStatusException;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

import javax.crypto.Mac;
import javax.crypto.spec.SecretKeySpec;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.security.GeneralSecurityException;
import java.time.Instant;
import java.util.HexFormat;

/**
 * Sentry 내부 통합(Internal Integration)의 웹훅. issue(created, unresolved)와 event_alert(triggered)를 받는다.
 * 저장만 하고 바로 응답한다 (Sentry는 1초 안에 응답을 요구한다).
 */
@RestController
public class SentryWebhookController {

    private static final Logger log = LoggerFactory.getLogger(SentryWebhookController.class);

    private final IncidentService incidents;
    private final HubProperties properties;
    private final JsonMapper jsonMapper;

    private final Connectors connectors;

    public SentryWebhookController(IncidentService incidents, HubProperties properties, JsonMapper jsonMapper, Connectors connectors) {
        this.connectors = connectors;
        this.incidents = incidents;
        this.properties = properties;
        this.jsonMapper = jsonMapper;
    }

    @PostMapping("/webhooks/sentry")
    public void receive(@RequestHeader(value = "Sentry-Hook-Resource", required = false) String resource,
                        @RequestHeader(value = "Sentry-Hook-Signature", required = false) String signature,
                        HttpServletRequest request) throws IOException {
        byte[] body = request.getInputStream().readAllBytes();
        verify(signature, body);

        JsonNode payload = jsonMapper.readTree(new String(body, StandardCharsets.UTF_8));
        String action = payload.path("action").asString("");
        JsonNode item;
        String issueId;
        String project;
        String url;
        if ("issue".equals(resource) && (action.equals("created") || action.equals("unresolved"))) {
            item = payload.path("data").path("issue");
            issueId = item.path("id").asString("");
            project = item.path("project").path("slug").asString("");
            url = item.path("web_url").asString("");
        } else if ("event_alert".equals(resource) && action.equals("triggered")) {
            item = payload.path("data").path("event");
            issueId = item.path("issue_id").asString("");
            project = item.path("project").asString("");
            url = item.path("web_url").asString("");
        } else {
            return; // 설치 확인, 해결 처리 등은 받기만 한다.
        }

        HubProperties.Route route = route(project, item);
        if (route == null || issueId.isEmpty()) {
            log.warn("연결 설정이 없는 Sentry 알림을 버립니다. project={}, issueId={}", project, issueId);
            return;
        }
        String message = item.path("title").asString("") + "\n" + item.path("culprit").asString("") + "\n" + url;
        long id = incidents.receive(new AlertRequest(route.service(), route.type(), "sentry-" + issueId,
                Instant.now(), message, null));
        incidents.linkSentry(id, issueId);
    }

    /** 설정에 적힌 순서대로 처음 맞는 것을 쓴다. contains가 비어 있으면 그 프로젝트의 모든 알림. */
    private HubProperties.Route route(String project, JsonNode item) {
        String haystack = String.join("\n", item.path("title").asString(""), item.path("culprit").asString(""),
                item.path("logger").asString(""), item.path("message").asString(""));
        return properties.sentry().routes().stream()
                .filter(r -> project.equals(r.project()))
                .filter(r -> r.contains() == null || r.contains().isBlank() || haystack.contains(r.contains()))
                .filter(r -> connectors.services().contains(r.service()))
                .findFirst().orElse(null);
    }

    private void verify(String signature, byte[] body) {
        String secret = properties.sentry().clientSecret();
        if (secret == null || secret.isBlank() || signature == null) {
            throw new ResponseStatusException(HttpStatus.UNAUTHORIZED);
        }
        try {
            Mac mac = Mac.getInstance("HmacSHA256");
            mac.init(new SecretKeySpec(secret.getBytes(StandardCharsets.UTF_8), "HmacSHA256"));
            if (!Tokens.matches(signature, HexFormat.of().formatHex(mac.doFinal(body)))) {
                log.warn("Sentry 요청 서명 확인 실패. Client Secret을 확인하세요.");
                throw new ResponseStatusException(HttpStatus.UNAUTHORIZED);
            }
        } catch (GeneralSecurityException e) {
            throw new IllegalStateException(e);
        }
    }
}
