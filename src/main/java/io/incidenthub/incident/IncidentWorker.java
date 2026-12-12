package io.incidenthub.incident;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;

import java.time.Instant;

/** DB를 큐로 쓴다. 인스턴스 1개를 전제로 한다. */
@Component
public class IncidentWorker {

    private static final Logger log = LoggerFactory.getLogger(IncidentWorker.class);

    private final IncidentRepository incidents;
    private final IncidentService service;

    public IncidentWorker(IncidentRepository incidents, IncidentService service) {
        this.incidents = incidents;
        this.service = service;
    }

    @Scheduled(fixedDelayString = "${hub.worker-delay:1s}")
    public void run() {
        for (Long id : incidents.due(Instant.now())) {
            try {
                service.advance(id);
            } catch (RuntimeException e) {
                log.error("failed to advance incident. incidentId={}", id, e);
            }
        }
    }
}
