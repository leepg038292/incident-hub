package io.incidenthub.analysis;

import io.incidenthub.ai.Model;
import io.incidenthub.config.HubProperties;
import io.incidenthub.connector.Connectors;
import io.incidenthub.incident.Incident;
import io.incidenthub.incident.IncidentService;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.stereotype.Component;
import tools.jackson.core.type.TypeReference;
import tools.jackson.databind.json.JsonMapper;

import java.time.Instant;
import java.util.LinkedHashMap;
import java.util.Map;

/** 장애 하나에 가설 검증을 돌리고 결과를 남긴다. 실패해도 복구 흐름은 그대로다. */
@Component
public class Analyzer {

    private static final Logger log = LoggerFactory.getLogger(Analyzer.class);

    private final ObjectProvider<Model> model;
    private final HubProperties properties;
    private final IncidentService incidents;
    private final AnalysisRunRepository runs;
    private final JsonMapper jsonMapper;
    private final Connectors connectors;

    public Analyzer(ObjectProvider<Model> model, HubProperties properties, IncidentService incidents,
                    AnalysisRunRepository runs, JsonMapper jsonMapper,
                    Connectors connectors) {
        this.connectors = connectors;
        this.model = model;
        this.properties = properties;
        this.incidents = incidents;
        this.runs = runs;
        this.jsonMapper = jsonMapper;
    }

    /** 요약에도 같은 것을 준다. 저장소가 설정돼 있지 않으면 빈 글이다. */
    public String context(Incident incident) {
        try {
            return evidence(incident).initial();
        } catch (RuntimeException e) {
            log.warn("코드와 로그를 읽지 못했습니다. incidentId={} {}", incident.getId(), e.getMessage());
            return "";
        }
    }

    public void analyze(Incident incident) {
        Model ai = model.getIfAvailable();
        if (ai == null || !properties.ai().analysis()) {
            return;
        }
        AnalysisRun run = new AnalysisRun();
        run.incidentId = incident.getId();
        run.startedAt = Instant.now();
        incidents.saveConclusion(incident.getId(), "분석 중…", null);
        try {
            var result = new HypothesisLoop(ai, properties.ai().maxCalls()).analyze(log(incident), evidence(incident));
            run.rounds = result.rounds();
            run.calls = result.calls();
            run.inputTokens = result.inputTokens();
            run.outputTokens = result.outputTokens();
            run.findings = jsonMapper.writeValueAsString(result.findings());
            incidents.saveConclusion(incident.getId(), result.text(), "원인 분석 완료");
        } catch (RuntimeException e) {
            log.warn("원인 분석 실패. incidentId={} {}", incident.getId(), e.getMessage());
            run.failed = true;
            incidents.saveConclusion(incident.getId(), "[미확정] 분석을 끝내지 못함", "원인 분석 실패");
        }
        run.finishedAt = Instant.now();
        log.info("원인 분석 incidentId={} failed={} rounds={} calls={} inputTokens={} outputTokens={} seconds={}",
                incident.getId(), run.failed, run.rounds, run.calls, run.inputTokens, run.outputTokens,
                java.time.Duration.between(run.startedAt, run.finishedAt).toSeconds());
        runs.save(run);
    }

    private static String log(Incident incident) {
        return incident.getDetail() + (incident.getTrace() == null ? "" : "\n\n" + incident.getTrace());
    }

    private Evidence evidence(Incident incident) {
        String service = incident.getService();
        var git = connectors.active(service, "git");
        String repo = git.map(g -> g.get("repo")).orElse(null);
        String ref = git.map(g -> g.get("ref")).filter(r -> !r.isBlank()).orElse("HEAD");
        String logFile = connectors.active(service, "logfile").map(l -> l.get("path")).orElse(null);
        boolean known = connectors.services().contains(service);
        return Evidence.of(repo, ref, incident.getRelease(), logFile, log(incident), incident.getTraceId(),
                        known && (properties.ai() == null || properties.ai().logFlow()),
                        known && (properties.ai() == null || properties.ai().codeGraph()))
                .with(snapshots(incident))
                .with(connectors.onAnalysis(service, incident.getFirstSeen()))
                .recheckWith(source -> connectors.onAnalysis(service, incident.getFirstSeen()).get(source));
    }

    /** 알림 직후에 저장해 둔 것. 저장할 때의 순서를 지킨다. */
    private Map<String, String> snapshots(Incident incident) {
        return incident.getSnapshots() == null ? Map.of()
                : jsonMapper.readValue(incident.getSnapshots(), new TypeReference<LinkedHashMap<String, String>>() {
        });
    }
}
