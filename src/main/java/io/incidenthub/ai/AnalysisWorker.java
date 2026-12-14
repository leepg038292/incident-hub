package io.incidenthub.ai;

import io.incidenthub.analysis.Analyzer;
import io.incidenthub.connector.Connectors;
import io.incidenthub.incident.Incident;
import io.incidenthub.incident.IncidentService;
import io.incidenthub.incident.Masker;
import io.incidenthub.sentry.SentryEvents;
import jakarta.annotation.PreDestroy;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;

import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;

/**
 * 장애마다 한 번: 스택트레이스 가져오기 → AI 요약 → (켜져 있으면) 원인 분석. 모델 호출은 느리므로 별도 스레드에서 돌려
 * 영향 건 조회와 상황판이 기다리지 않게 한다.
 */
@Component
class AnalysisWorker {

    private static final Logger log = LoggerFactory.getLogger(AnalysisWorker.class);

    private final IncidentService incidents;
    private final ObjectProvider<Summarizer> summarizer;
    private final ExecutorService executor = Executors.newSingleThreadExecutor();
    /** 지금 상태는 앞 장애의 분석을 기다리지 않고 바로 모은다. */
    private final ExecutorService snapshots = Executors.newSingleThreadExecutor();
    private final Connectors connectors;
    private final ScheduledExecutorService sampler = Executors.newSingleThreadScheduledExecutor();
    private final Set<Long> running = ConcurrentHashMap.newKeySet();

    private final SentryEvents sentry;
    private final Analyzer analyzer;

    AnalysisWorker(IncidentService incidents, ObjectProvider<Summarizer> summarizer,
                   SentryEvents sentry, Analyzer analyzer, Connectors connectors) {
        this.connectors = connectors;
        this.sentry = sentry;
        this.analyzer = analyzer;
        this.incidents = incidents;
        this.summarizer = summarizer;
        // AI를 켠 경우에만 평소 상태를 본다.
        if (summarizer.getIfAvailable() != null) {
            sampler.scheduleWithFixedDelay(connectors::tick, 0, 5, TimeUnit.SECONDS);
        }
    }

    @Scheduled(fixedDelayString = "${hub.ai.poll-delay:2s}")
    public void dispatch() {
        Summarizer model = summarizer.getIfAvailable();
        if (model == null) {
            return;
        }
        for (Long id : incidents.unanalyzed()) {
            if (running.add(id)) {
                Future<?> snapshot = snapshots.submit(() -> snapshot(id));
                executor.submit(() -> {
                    try {
                        snapshot.get(30, TimeUnit.SECONDS);
                    } catch (Exception e) {
                        log.warn("지금 상태 없이 계속합니다. incidentId={} {}", id, e.toString());
                    }
                    analyze(model, id);
                });
            }
        }
    }

    private void analyze(Summarizer model, long id) {
        try {
            fetchTrace(id);
            incidents.find(id).ifPresent(incident -> {
                try {
                    String input = incident.getDetail()
                            + (incident.getTrace() == null ? "" : "\n\n" + incident.getTrace())
                            + "\n\n" + analyzer.context(incident);
                    Summarizer.Summary result = model.summarize(input);
                    incidents.saveAnalysis(id, result.summary(), result.causes());
                } catch (RuntimeException e) {
                    log.warn("AI 요약 실패. AI 칸을 비우고 계속합니다. incidentId={} {}", id, e.getMessage());
                    incidents.saveAnalysis(id, null, null);
                }
                analyzer.analyze(incident);
            });
        } finally {
            running.remove(id);
        }
    }

    private void snapshot(long id) {
        incidents.find(id).ifPresent(incident -> {
            Map<String, String> found = new LinkedHashMap<>();
            connectors.onAlert(incident.getService()).forEach((source, text) ->
                    found.put(source, Masker.mask(text, connectors.maxLength(source))));
            incidents.saveSnapshots(id, found);
        });
    }

    private void fetchTrace(long id) {
        String issueId = incidents.find(id).map(Incident::getSentryIssueId).orElse(null);
        if (issueId == null) {
            return;
        }
        try {
            sentry.latest(issueId).ifPresent(t -> incidents.saveTrace(id, t.text(), t.traceId(), t.release()));
        } catch (RuntimeException e) {
            log.warn("Sentry에서 스택트레이스를 가져오지 못했습니다. incidentId={} {}", id, e.getMessage());
        }
    }

    @PreDestroy
    void stop() {
        executor.shutdownNow();
        snapshots.shutdownNow();
        sampler.shutdownNow();
    }
}
