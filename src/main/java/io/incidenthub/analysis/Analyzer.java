package io.incidenthub.analysis;

import io.incidenthub.ai.Model;
import io.incidenthub.config.HubProperties;
import io.incidenthub.incident.Incident;
import io.incidenthub.incident.IncidentService;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.stereotype.Component;
import tools.jackson.databind.json.JsonMapper;

import java.time.Instant;

/** 장애 하나에 가설 검증을 돌리고 결과를 남긴다. 실패해도 복구 흐름은 그대로다. */
@Component
public class Analyzer {

    private static final Logger log = LoggerFactory.getLogger(Analyzer.class);

    private final ObjectProvider<Model> model;
    private final HubProperties properties;
    private final IncidentService incidents;
    private final AnalysisRunRepository runs;
    private final JsonMapper jsonMapper;

    public Analyzer(ObjectProvider<Model> model, HubProperties properties, IncidentService incidents,
                    AnalysisRunRepository runs, JsonMapper jsonMapper) {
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
        var target = properties.services().get(incident.getService());
        return target == null
                ? Evidence.of(null, null, null, null, log(incident), incident.getTraceId(), false, false)
                : Evidence.of(target.repo(), target.ref(), incident.getRelease(), target.logFile(),
                log(incident), incident.getTraceId(), properties.ai() == null || properties.ai().logFlow(),
                properties.ai() == null || properties.ai().codeGraph())
                .withMetrics(Metrics.describe(target.metrics(), incident.getFirstSeen()))
                .withDbState(incident.getDbState())
                .withThreads(incident.getThreadDump());
    }
}
