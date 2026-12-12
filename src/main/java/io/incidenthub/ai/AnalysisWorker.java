package io.incidenthub.ai;

import io.incidenthub.incident.IncidentService;
import jakarta.annotation.PreDestroy;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;

import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

/**
 * 장애마다 AI 요약을 한 번 시도한다. 모델 호출은 느리므로 별도 스레드에서 돌려
 * 영향 건 조회와 상황판이 기다리지 않게 한다.
 */
@Component
class AnalysisWorker {

    private static final Logger log = LoggerFactory.getLogger(AnalysisWorker.class);

    private final IncidentService incidents;
    private final ObjectProvider<Summarizer> summarizer;
    private final ExecutorService executor = Executors.newSingleThreadExecutor();
    private final Set<Long> running = ConcurrentHashMap.newKeySet();

    AnalysisWorker(IncidentService incidents, ObjectProvider<Summarizer> summarizer) {
        this.incidents = incidents;
        this.summarizer = summarizer;
    }

    @Scheduled(fixedDelayString = "${hub.ai.poll-delay:2s}")
    public void dispatch() {
        Summarizer model = summarizer.getIfAvailable();
        if (model == null) {
            return;
        }
        for (Long id : incidents.unanalyzed()) {
            if (running.add(id)) {
                executor.submit(() -> analyze(model, id));
            }
        }
    }

    private void analyze(Summarizer model, long id) {
        try {
            incidents.find(id).ifPresent(incident -> {
                try {
                    Summarizer.Summary result = model.summarize(incident.getDetail());
                    incidents.saveAnalysis(id, result.summary(), result.causes());
                } catch (RuntimeException e) {
                    log.warn("AI 요약 실패. AI 칸을 비우고 계속합니다. incidentId={} {}", id, e.getMessage());
                    incidents.saveAnalysis(id, null, null);
                }
            });
        } finally {
            running.remove(id);
        }
    }

    @PreDestroy
    void stop() {
        executor.shutdownNow();
    }
}
