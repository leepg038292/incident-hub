package io.incidenthub.slack;

import io.incidenthub.config.HubProperties;
import io.incidenthub.incident.Incident;
import io.incidenthub.incident.IncidentRepository;
import io.incidenthub.incident.IncidentService;
import io.incidenthub.incident.IncidentStatus;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.http.HttpHeaders;
import org.springframework.http.client.SimpleClientHttpRequestFactory;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;
import org.springframework.web.client.RestClient;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

import java.time.Duration;
import java.util.*;

/** 장애 1건당 Slack 메시지 1개를 만들고 갱신한다. 상태의 기준은 DB다. */
@Component
public class SlackBoard {

    private static final Logger log = LoggerFactory.getLogger(SlackBoard.class);

    private final IncidentRepository incidents;
    private final IncidentService service;
    private final HubProperties properties;
    private final JsonMapper jsonMapper;
    private final RestClient restClient;
    /** 마지막으로 보낸 내용. 같으면 다시 보내지 않는다. 재시작하면 한 번 더 보낼 뿐이다. */
    private final Map<Long, String> lastSent = new HashMap<>();

    public SlackBoard(IncidentRepository incidents, IncidentService service, HubProperties properties,
                      JsonMapper jsonMapper) {
        this.incidents = incidents;
        this.service = service;
        this.properties = properties;
        this.jsonMapper = jsonMapper;
        SimpleClientHttpRequestFactory factory = new SimpleClientHttpRequestFactory();
        factory.setConnectTimeout(Duration.ofSeconds(3));
        factory.setReadTimeout(Duration.ofSeconds(10));
        this.restClient = RestClient.builder().requestFactory(factory).build();
    }

    @Scheduled(fixedDelayString = "${hub.board-delay:2s}")
    public void publish() {
        if (!properties.slack().enabled()) {
            return;
        }
        for (Long id : incidents.dirtyBoards()) {
            // 먼저 표시를 지운다. 보내는 동안 바뀌면 다시 표시되어 다음 회차에 보낸다.
            service.markBoard(id, false, null);
            try {
                service.find(id).ifPresent(this::send);
            } catch (RuntimeException e) {
                log.warn("Slack message failed. incidentId={}", id, e);
                service.markBoard(id, true, null);
            }
        }
    }

    private void send(Incident incident) {
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("channel", properties.slack().channel());
        body.put("text", text(incident));
        body.put("blocks", blocks(incident));
        boolean update = incident.getSlackTs() != null;
        if (update) {
            body.put("ts", incident.getSlackTs());
        }
        String json = jsonMapper.writeValueAsString(body);
        if (update && json.equals(lastSent.get(incident.getId()))) {
            return;
        }
        String response = restClient.post()
                .uri(properties.slack().baseUrl() + (update ? "/chat.update" : "/chat.postMessage"))
                .header(HttpHeaders.AUTHORIZATION, "Bearer " + properties.slack().botToken())
                .header(HttpHeaders.CONTENT_TYPE, "application/json; charset=utf-8")
                .body(json)
                .retrieve()
                .body(String.class);
        JsonNode result = jsonMapper.readTree(response);
        if (!result.path("ok").asBoolean(false)) {
            throw new IllegalStateException("Slack error: " + result.path("error").asString("unknown"));
        }
        if (!update) {
            String ts = result.path("ts").asString();
            service.markBoard(incident.getId(), null, ts);
            body.put("ts", ts);
            json = jsonMapper.writeValueAsString(body);
        }
        lastSent.put(incident.getId(), json);
    }

    String text(Incident i) {
        List<String> ids = service.ids(i);
        StringBuilder out = new StringBuilder();
        out.append("*장애 #").append(i.getId()).append("* ").append(escape(i.getService()))
                .append(" / ").append(escape(i.getType())).append('\n');
        out.append("상태: ").append(i.getStatus()).append("  |  알림 ").append(i.getOccurrences()).append("회\n");
        if (i.getAffectedCheckedAt() == null) {
            out.append("영향 건: 확인 전\n");
        } else {
            out.append("영향 건: ").append(ids.size()).append("건");
            if (!ids.isEmpty()) {
                out.append(" (").append(escape(String.join(", ", ids.subList(0, Math.min(ids.size(), 20)))));
                out.append(ids.size() > 20 ? ", ...)" : ")");
            }
            out.append('\n');
        }
        if (i.getDetail() != null) {
            String detail = i.getDetail().length() > 500 ? i.getDetail().substring(0, 500) : i.getDetail();
            out.append("알림 내용: ").append(escape(detail)).append('\n');
        }
        if (i.getAiSummary() != null) {
            out.append("AI 요약(추정): ").append(escape(i.getAiSummary())).append('\n');
            int n = 1;
            for (String cause : i.getAiCauses().split("\n")) {
                if (!cause.isBlank()) {
                    out.append("원인 후보 ").append(n++).append(": ").append(escape(cause)).append('\n');
                }
            }
        }
        if (i.getAnalysis() != null) {
            out.append("원인 분석(AI, 확인 필요)\n").append(escape(i.getAnalysis())).append('\n');
        }
        if (i.getApprovedBy() != null) {
            out.append("승인: ").append(escape(i.getApprovedBy())).append('\n');
        }
        if (i.getNote() != null) {
            out.append("참고: ").append(escape(i.getNote())).append('\n');
        }
        return out.toString();
    }

    private List<Object> blocks(Incident incident) {
        List<Object> blocks = new ArrayList<>();
        blocks.add(Map.of("type", "section", "text", Map.of("type", "mrkdwn", "text", text(incident))));
        if (incident.getStatus() == IncidentStatus.AWAITING_APPROVAL) {
            blocks.add(Map.of("type", "actions", "elements", List.of(Map.of(
                    "type", "button",
                    "style", "primary",
                    "action_id", "approve_recover",
                    "value", incident.getId() + ":" + incident.getSnapshotVersion(),
                    "text", Map.of("type", "plain_text",
                            "text", "복구 승인 (" + service.ids(incident).size() + "건)")))));
        }
        return blocks;
    }

    private static String escape(String text) {
        return text.replace("&", "&amp;").replace("<", "&lt;").replace(">", "&gt;");
    }
}
