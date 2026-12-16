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
     * L2. 재현할 수 있는 유형에서 살아 있는 가설(추정, 미확정) 최대 3개를 각각 격리 환경에서 재현해 본다.
     * 가설이 이름으로 말한 서비스 코드를 테스트가 부르지 않으면 재현으로 치지 않는다.
     * 재현된 것이 맨 위 추정 하나뿐일 때만 확정으로 올린다. 여럿이 같은 증상을 내면 어느 쪽인지 가를 수 없으므로 등급을 바꾸지 않는다.
     * 재현하지 못한 것은 반증이 아니라 이유만 붙인다. 환경이 없으면 아무것도 바꾸지 않는다.
     */
    private HypothesisLoop.Result reproduce(Model ai, Incident incident, HypothesisLoop.Result result) {
        var settings = connectors.active(incident.getService(), "repro");
        var git = connectors.active(incident.getService(), "git");
        if (settings.isEmpty() || git.isEmpty() || result.findings().isEmpty()
                || !REPRODUCIBLE.contains(result.type())) {
            return result;
        }
        var s = settings.get();
        var config = new Reproducer.Config(s.get("image"), s.get("prepare"), s.get("test"), s.get("db-image"),
                s.bind("db-env", Bindable.mapOf(String.class, String.class)).orElse(Map.of()), s.get("cache-mount"),
                s.get("timeout-seconds").isBlank() ? 600 : Integer.parseInt(s.get("timeout-seconds")),
                s.get("memory").isBlank() ? "2g" : s.get("memory"),
                s.get("extra-sources").isBlank() ? java.util.List.<String>of() : java.util.List.of(s.get("extra-sources").split(",")), s.get("hint"),
                s.get("repeat").isBlank() ? 3 : Math.max(1, Integer.parseInt(s.get("repeat"))));
        String ref = Optional.ofNullable(git.get().get("ref")).filter(r -> !r.isBlank()).orElse("HEAD");
        var findings = new ArrayList<>(result.findings());
        var outcomes = new java.util.HashMap<Integer, Reproducer.Result>();
        for (int i = 0; i < findings.size() && outcomes.size() < 3; i++) {
            var f = findings.get(i);
            if (f.grade() != HypothesisLoop.Grade.추정 && f.grade() != HypothesisLoop.Grade.미확정) {
                continue;
            }
            try {
                var runs = new ArrayList<Reproducer.Result>();
                for (int n = 0; n < config.repeat(); n++) {
                    Path source = null;
                    try {
                        source = Reproducer.export(git.get().get("repo"), ref);
                        runs.add(new Reproducer(ai, new Sandbox()::run).reproduce(source, f.claim(), log(incident), config));
                    } finally {
                        if (source != null) {
                            Reproducer.delete(source);
                        }
                    }
                    // 재현되지 않은 회차가 나오면 합친 결과가 재현됨일 수 없으므로 더 돌리지 않는다.
                    if (runs.getLast().verdict() != Reproducer.Verdict.재현됨) {
                        break;
                    }
                }
                var outcome = Reproducer.combine(runs);
                log.info("재현 검증 incidentId={} 가설{} {} {}", incident.getId(), i, outcome.verdict(), outcome.reason());
                outcomes.put(i, outcome);
            } catch (IOException | RuntimeException e) {
                log.warn("재현 검증을 하지 못함 incidentId={} {}", incident.getId(), e.getMessage());
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                return result;
            }
        }
        long reproduced = outcomes.values().stream().filter(o -> o.verdict() == Reproducer.Verdict.재현됨).count();
        boolean changed = false;
        for (var entry : outcomes.entrySet()) {
            var f = findings.get(entry.getKey());
            var o = entry.getValue();
            String note = switch (o.verdict()) {
                case 재현됨 -> "재현 가능(확정 근거는 아님): " + o.reason() + (reproduced > 1 ? ". 다른 가설도 재현돼 구분하지 못함" : ". 같은 증상을 내는 다른 원인은 배제하지 못함") + ". ";
                case 재현못함 -> "재현은 못 했음(반증은 아님): " + o.reason() + ". ";
                default -> "";
            };
            if (note.isEmpty()) {
                continue;
            }
            // 증상이 같다는 것만으로는 원인을 가릴 수 없다(4차 시험). 확정은 수정을 적용해 증상이 사라지는 것까지 확인하는 L3가 생길 때 연다.
            var grade = f.grade();
            findings.set(entry.getKey(), new HypothesisLoop.Finding(grade, f.claim(), f.refuteIf(), note + f.reason(), f.citations()));
            changed = true;
        }
        return changed ? new HypothesisLoop.Result(findings, result.rounds(), result.calls(), result.inputTokens(),
                result.outputTokens(), result.type()) : result;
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
