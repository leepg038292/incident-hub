package io.incidenthub.incident;

import io.incidenthub.alert.AlertRequest;
import io.incidenthub.config.HubProperties;
import io.incidenthub.target.TargetClient;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.dao.DataIntegrityViolationException;
import org.springframework.stereotype.Service;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;
import tools.jackson.core.type.TypeReference;
import tools.jackson.databind.json.JsonMapper;

import java.time.Instant;
import java.time.ZoneId;
import java.time.temporal.ChronoUnit;
import java.util.*;
import java.util.stream.Collectors;
import java.util.function.Consumer;

/**
 * 장애의 상태 전이를 모두 여기서 한다.
 * 외부 호출은 트랜잭션 밖에서 하고, 결과를 반영할 때 행을 잠근 뒤 상태가 그대로인지 확인한다.
 */
@Service
public class IncidentService {

    private static final Logger log = LoggerFactory.getLogger(IncidentService.class);

    private final IncidentRepository incidents;
    private final TimelineRepository timeline;
    private final TargetClient targets;
    private final HubProperties properties;
    private final JsonMapper jsonMapper;
    private final TransactionTemplate tx;

    public IncidentService(IncidentRepository incidents, TimelineRepository timeline, TargetClient targets,
                           HubProperties properties, JsonMapper jsonMapper, PlatformTransactionManager manager) {
        this.incidents = incidents;
        this.timeline = timeline;
        this.targets = targets;
        this.properties = properties;
        this.jsonMapper = jsonMapper;
        this.tx = new TransactionTemplate(manager);
    }

    // ---- 접수 ----

    public long receive(AlertRequest alert) {
        try {
            return tx.execute(status -> upsert(alert));
        } catch (DataIntegrityViolationException raced) {
            // 같은 알림이 동시에 들어와 다른 쪽이 먼저 만든 경우. 다시 하면 횟수만 늘어난다.
            return tx.execute(status -> upsert(alert));
        }
    }

    private long upsert(AlertRequest alert) {
        String openKey = String.join("|", alert.service(), alert.type(), alert.dedupKey());
        Instant at = alert.occurredAt() != null ? alert.occurredAt() : Instant.now();
        Incident incident = incidents.lockByOpenKey(openKey).orElse(null);
        boolean created = incident == null;
        if (created) {
            incident = Incident.open(alert.service(), alert.type(), openKey, at);
            incident.detail = Masker.mask(alert.message());
        }
        incident.occurrences++;
        if (at.isAfter(incident.lastSeen)) {
            incident.lastSeen = at;
        }
        if (alert.conditions() != null && !alert.conditions().isEmpty()) {
            incident.alertConditions = write(alert.conditions());
        }
        if (created) {
            incidents.saveAndFlush(incident);
            record(incident, "alert", "장애 접수");
        } else if (incident.status == IncidentStatus.NEEDS_HUMAN) {
            incident.status = IncidentStatus.RECEIVED;
            incident.attempts = 0;
            incident.nextRunAt = Instant.now();
            record(incident, "alert", "알림이 다시 와서 다시 조회");
        } else if (incident.status == IncidentStatus.AWAITING_APPROVAL) {
            incident.reassess = true;
            incident.nextRunAt = Instant.now();
        }
        incident.boardDirty = true;
        return incident.id;
    }

    // ---- 사람의 결정 ----

    /** @return 승인되면 true. 상태가 다르거나 영향 건 목록이 바뀌었으면 false */
    public boolean approve(long id, int snapshotVersion, String actor) {
        return Boolean.TRUE.equals(tx.execute(status -> {
            Incident incident = incidents.lockById(id).orElse(null);
            if (incident == null || incident.status != IncidentStatus.AWAITING_APPROVAL
                    || incident.snapshotVersion != snapshotVersion) {
                return false;
            }
            incident.status = IncidentStatus.RECOVERING;
            incident.approvedBy = actor;
            incident.approvedAt = Instant.now();
            incident.requestId = UUID.randomUUID().toString();
            incident.reassess = false;
            incident.attempts = 0;
            incident.nextRunAt = Instant.now();
            incident.boardDirty = true;
            record(incident, actor, "복구 승인 (" + ids(incident).size() + "건)");
            return true;
        }));
    }

    /** 사람이 직접 처리한 장애를 닫는다. */
    public boolean close(long id, String actor) {
        return Boolean.TRUE.equals(tx.execute(status -> {
            Incident incident = incidents.lockById(id).orElse(null);
            if (incident == null || (incident.status != IncidentStatus.NEEDS_HUMAN
                    && incident.status != IncidentStatus.AWAITING_APPROVAL)) {
                return false;
            }
            incident.status = IncidentStatus.RESOLVED;
            incident.openKey = null;
            incident.boardDirty = true;
            record(incident, actor, "사람이 종료");
            return true;
        }));
    }

    public void note(long id, String actor, String message) {
        tx.executeWithoutResult(status -> incidents.findById(id).ifPresent(i -> record(i, actor, message)));
    }

    // ---- 뒤에서 하는 일 ----

    public void advance(long id) {
        Incident incident = incidents.findById(id).orElse(null);
        if (incident == null) {
            return;
        }
        switch (incident.status) {
            case RECEIVED, ASSESSING, AWAITING_APPROVAL -> assess(incident);
            case RECOVERING -> recover(incident);
            case VERIFYING -> verify(incident);
            default -> {
            }
        }
    }

    private void assess(Incident seen) {
        HubProperties.Target target = properties.services().get(seen.service);
        HubProperties.IncidentType type = target == null ? null : target.types().get(seen.type);
        if (type == null) {
            apply(seen, i -> handOver(i, "영향 건 조회가 설정되지 않은 장애 유형"));
            return;
        }
        Map<String, String> conditions = new LinkedHashMap<>();
        Map<String, String> fromAlert = seen.alertConditions == null ? Map.of() : read(seen.alertConditions);
        for (String name : type.conditions()) {
            String value = fromAlert.get(name);
            // from, to는 알림 시각으로 채울 수 있다. 나머지는 알림이 줘야 한다.
            if (value == null && name.equals("from")) {
                value = time(seen.firstSeen.minus(type.lookback()));
            }
            if (value == null && name.equals("to")) {
                value = time(seen.lastSeen.plusSeconds(1));
            }
            if (value == null) {
                apply(seen, i -> handOver(i, "조회 조건이 없음: " + name));
                return;
            }
            conditions.put(name, value);
        }
        TargetClient.Affected result = targets.affected(target, seen.type, conditions);
        apply(seen, incident -> {
            incident.reassess = false;
            if (!result.ok()) {
                if (incident.status != IncidentStatus.AWAITING_APPROVAL) {
                    incident.status = IncidentStatus.ASSESSING;
                }
                retry(incident, "영향 건 확인 불가: " + result.reason());
                return;
            }
            incident.conditions = write(conditions);
            incident.affectedCheckedAt = Instant.now();
            incident.attempts = 0;
            boolean changed = incident.affectedIds == null || !ids(incident).equals(result.ids());
            if (changed) {
                incident.affectedIds = write(result.ids());
                incident.snapshotVersion++;
                record(incident, "hub", "영향 건 " + result.ids().size() + "건 확인");
            }
            if (result.ids().isEmpty()) {
                handOver(incident, "영향 건이 0건. 알림 내용을 확인해야 함");
            } else if (!target.recoverable()) {
                handOver(incident, "복구 API가 없는 서비스");
            } else {
                incident.status = IncidentStatus.AWAITING_APPROVAL;
                incident.note = null;
            }
        });
    }

    private void recover(Incident seen) {
        HubProperties.Target target = properties.services().get(seen.service);
        if (target == null) {
            apply(seen, i -> handOver(i, "서비스 설정이 없음"));
            return;
        }
        Map<String, String> conditions = read(seen.conditions);
        TargetClient.Affected current = targets.affected(target, seen.type, conditions);
        if (!current.ok()) {
            apply(seen, i -> retry(i, "복구 전 조회 불가: " + current.reason()));
            return;
        }
        // 승인한 목록에 없던 건이 있으면 다시 승인받는다. 줄어든 것은 남은 것만 처리한다.
        if (!new HashSet<>(ids(seen)).containsAll(current.ids())) {
            apply(seen, i -> {
                i.status = IncidentStatus.AWAITING_APPROVAL;
                i.affectedIds = write(current.ids());
                i.snapshotVersion++;
                i.note = "승인 뒤 영향 건이 달라져 다시 승인 필요";
                record(i, "hub", i.note);
            });
            return;
        }
        String outcome = "복구 요청 " + current.ids().size() + "건";
        if (!current.ids().isEmpty()) {
            try {
                targets.recover(target, seen.type, conditions, current.ids(), seen.requestId);
            } catch (RuntimeException e) {
                log.warn("recover call failed. incidentId={}", seen.id, e);
                outcome = "복구 호출 결과를 알 수 없음. 확인으로 판정";
            }
        }
        String message = outcome;
        apply(seen, i -> {
            i.status = IncidentStatus.VERIFYING;
            i.attempts = 0;
            i.nextRunAt = Instant.now();
            record(i, "hub", message);
        });
    }

    private void verify(Incident seen) {
        HubProperties.Target target = properties.services().get(seen.service);
        if (target == null) {
            apply(seen, i -> handOver(i, "서비스 설정이 없음"));
            return;
        }
        TargetClient.Verify result = targets.verify(target, seen.type, read(seen.conditions));
        apply(seen, incident -> {
            if (!result.ok()) {
                retry(incident, "확인 불가: " + result.reason());
            } else if (result.remaining() > 0) {
                handOver(incident, "복구 뒤에도 " + result.remaining() + "건 남음");
            } else if (incident.lastSeen.isAfter(incident.approvedAt)) {
                // 승인 뒤에 새 알림이 왔으면 닫지 않고 다시 조회한다.
                incident.status = IncidentStatus.RECEIVED;
                incident.attempts = 0;
                incident.nextRunAt = Instant.now();
                record(incident, "hub", "복구 중에 새 알림이 있어 다시 조회");
            } else {
                incident.status = IncidentStatus.RESOLVED;
                incident.openKey = null;
                incident.note = null;
                record(incident, "hub", "남은 건 0. 종료");
            }
        });
    }

    private void apply(Incident seen, Consumer<Incident> change) {
        tx.executeWithoutResult(status -> {
            Incident current = incidents.lockById(seen.id).orElse(null);
            if (current == null || current.status != seen.status) {
                return; // 그 사이 다른 결정이 있었으면 이번 결과는 버린다.
            }
            change.accept(current);
            current.boardDirty = true;
        });
    }

    private void retry(Incident incident, String reason) {
        incident.attempts++;
        incident.note = reason;
        incident.nextRunAt = Instant.now().plus(properties.retryDelay());
        if (incident.attempts >= properties.maxAttempts()) {
            handOver(incident, reason + " (재시도 한도 초과)");
        }
    }

    private void handOver(Incident incident, String reason) {
        incident.status = IncidentStatus.NEEDS_HUMAN;
        incident.note = reason;
        incident.reassess = false;
        record(incident, "hub", reason);
    }

    // ---- 조회와 기록 ----

    /** Slack 상황판의 전송 상태. null인 값은 바꾸지 않는다. */
    public void markBoard(long id, Boolean dirty, String slackTs) {
        tx.executeWithoutResult(status -> incidents.lockById(id).ifPresent(incident -> {
            if (dirty != null) {
                incident.boardDirty = dirty;
            }
            if (slackTs != null) {
                incident.slackTs = slackTs;
            }
        }));
    }

    public List<Long> unanalyzed() {
        return incidents.unanalyzed();
    }

    /** AI 결과를 저장한다. 실패했으면 summary가 null이고, 상태는 어느 쪽이든 바꾸지 않는다. */
    public void saveAnalysis(long id, String summary, List<String> causes) {
        tx.executeWithoutResult(status -> incidents.lockById(id).ifPresent(incident -> {
            incident.aiDone = true;
            if (summary == null || summary.isBlank()) {
                return;
            }
            incident.aiSummary = shorten(Masker.mask(summary), 200);
            incident.aiCauses = shorten(causes.stream().limit(3)
                    .map(cause -> shorten(Masker.mask(cause).replace('\n', ' '), 250))
                    .collect(Collectors.joining("\n")), 1000);
            incident.boardDirty = true;
            record(incident, "ai", "원인 후보 " + Math.min(causes.size(), 3) + "개 작성(추정)");
        }));
    }

    private static String shorten(String text, int max) {
        return text.length() > max ? text.substring(0, max) : text;
    }

    public void linkSentry(long id, String issueId) {
        tx.executeWithoutResult(status -> incidents.lockById(id).ifPresent(incident -> incident.sentryIssueId = issueId));
    }

    public void saveDbState(long id, String state) {
        tx.executeWithoutResult(status -> incidents.lockById(id)
                .ifPresent(incident -> incident.dbState = Masker.mask(state, 3000)));
    }

    public void saveThreadDump(long id, String dump) {
        tx.executeWithoutResult(status -> incidents.lockById(id)
                .ifPresent(incident -> incident.threadDump = Masker.mask(dump, 4000)));
    }

    public void saveTrace(long id, String trace, String traceId, String release) {
        tx.executeWithoutResult(status -> incidents.lockById(id).ifPresent(incident -> {
            incident.trace = Masker.mask(trace, 8000);
            incident.traceId = traceId;
            incident.releaseSha = release;
            record(incident, "sentry", "스택트레이스를 가져옴");
        }));
    }

    /** 원인 분석의 진행 상황과 결과. 장애 상태는 바꾸지 않는다. */
    public void saveConclusion(long id, String analysis, String event) {
        tx.executeWithoutResult(status -> incidents.lockById(id).ifPresent(incident -> {
            incident.analysis = Masker.mask(analysis, 3000);
            incident.boardDirty = true;
            if (event != null) {
                record(incident, "analysis", event);
            }
        }));
    }

    public Optional<Incident> find(long id) {
        return incidents.findById(id);
    }

    public List<String> ids(Incident incident) {
        return incident.affectedIds == null ? List.of()
                : jsonMapper.readValue(incident.affectedIds, new TypeReference<List<String>>() {
                });
    }

    /** 타임라인만으로 만드는 장애 기록 초안. 원인과 재발 방지는 사람이 채운다. */
    public String report(Incident incident) {
        StringBuilder out = new StringBuilder("# 장애 기록 #" + incident.id + "\n\n");
        out.append("- 서비스: ").append(incident.service).append('\n');
        out.append("- 유형: ").append(incident.type).append('\n');
        out.append("- 상태: ").append(incident.status).append('\n');
        out.append("- 처음 / 마지막 알림: ").append(time(incident.firstSeen)).append(" / ")
                .append(time(incident.lastSeen)).append(" (").append(incident.occurrences).append("회)\n");
        out.append("- 영향 건: ").append(ids(incident).size()).append("건 ").append(ids(incident)).append("\n\n");
        out.append("## 타임라인\n");
        for (TimelineEntry e : timeline.findByIncidentIdOrderById(incident.id)) {
            out.append("- ").append(time(e.getAt())).append(" [").append(e.getActor()).append("] ")
                    .append(e.getMessage()).append('\n');
        }
        if (incident.analysis != null) {
            out.append("\n## 원인 분석 (AI, 확인 필요)\n").append(incident.analysis).append('\n');
        }
        out.append("\n## 원인\n(작성 필요)\n\n## 재발 방지\n(작성 필요)\n");
        return out.toString();
    }

    private void record(Incident incident, String actor, String message) {
        timeline.save(new TimelineEntry(incident.id, actor, message));
    }

    private static String time(Instant instant) {
        return instant.truncatedTo(ChronoUnit.SECONDS).atZone(ZoneId.systemDefault())
                .toOffsetDateTime().toString();
    }

    private Map<String, String> read(String json) {
        return jsonMapper.readValue(json, new TypeReference<LinkedHashMap<String, String>>() {
        });
    }

    private String write(Object value) {
        return jsonMapper.writeValueAsString(value);
    }
}
