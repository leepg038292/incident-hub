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

import io.incidenthub.verify.Reproducer;
import io.incidenthub.verify.Sandbox;
import org.springframework.boot.context.properties.bind.Bindable;

import java.io.IOException;
import java.nio.file.Path;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Optional;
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
            result = reproduce(ai, incident, result);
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

    /**
     * L2. 재현할 수 있는 유형의 맨 위 추정을 격리 환경에서 재현해 본다. 같은 증상이 나면 확정으로 올리고,
     * 재현하지 못해도 등급은 그대로 두고 이유만 붙인다(재현 실패는 반증이 아니다). 환경이 없으면 아무것도 바꾸지 않는다.
     */
    private HypothesisLoop.Result reproduce(Model ai, Incident incident, HypothesisLoop.Result result) {
        var settings = connectors.active(incident.getService(), "repro");
        var git = connectors.active(incident.getService(), "git");
        if (settings.isEmpty() || git.isEmpty() || result.findings().isEmpty()
                || !REPRODUCIBLE.contains(result.type())) {
            return result;
        }
        var top = result.findings().getFirst();
        if (top.grade() != HypothesisLoop.Grade.추정) {
            return result;
        }
        Path source = null;
        try {
            String ref = Optional.ofNullable(git.get().get("ref")).filter(r -> !r.isBlank()).orElse("HEAD");
            source = Reproducer.export(git.get().get("repo"), ref);
            var s = settings.get();
            var config = new Reproducer.Config(s.get("image"), s.get("prepare"), s.get("test"), s.get("db-image"),
                    s.bind("db-env", Bindable.mapOf(String.class, String.class)).orElse(Map.of()), s.get("cache-mount"),
                    s.get("timeout-seconds").isBlank() ? 600 : Integer.parseInt(s.get("timeout-seconds")),
                    s.get("memory").isBlank() ? "2g" : s.get("memory"));
            var outcome = new Reproducer(ai, new Sandbox()::run).reproduce(source, top.claim(), log(incident), config);
            log.info("재현 검증 incidentId={} {} {}", incident.getId(), outcome.verdict(), outcome.reason());
            var findings = new ArrayList<>(result.findings());
            switch (outcome.verdict()) {
                case 재현됨 -> findings.set(0, new HypothesisLoop.Finding(HypothesisLoop.Grade.확정, top.claim(), top.refuteIf(),
                        "재현 검증 통과: " + outcome.reason() + ". 같은 증상을 내는 다른 원인은 배제하지 못함. " + top.reason(), top.citations()));
                case 재현못함 -> findings.set(0, new HypothesisLoop.Finding(top.grade(), top.claim(), top.refuteIf(),
                        "재현은 못 했음(반증은 아님): " + outcome.reason() + ". " + top.reason(), top.citations()));
                default -> {
                    return result;
                }
            }
            return new HypothesisLoop.Result(findings, result.rounds(), result.calls(), result.inputTokens(),
                    result.outputTokens(), result.type());
        } catch (IOException | RuntimeException e) {
            log.warn("재현 검증을 하지 못함 incidentId={} {}", incident.getId(), e.getMessage());
            return result;
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            return result;
        } finally {
            if (source != null) {
                Reproducer.delete(source);
            }
        }
    }

    private static final java.util.Set<String> REPRODUCIBLE = java.util.Set.of(
            "DB잠금_데드락", "코드_예외", "캐시_데이터불일치", "느린쿼리_N+1");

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
