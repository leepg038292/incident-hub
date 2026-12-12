package io.incidenthub.incident;

import io.incidenthub.config.HubProperties;
import io.incidenthub.config.Tokens;
import org.springframework.http.HttpStatus;
import org.springframework.web.bind.annotation.*;
import org.springframework.web.server.ResponseStatusException;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/** Slack 없이도 조회, 승인, 종료를 할 수 있는 관리용 API */
@RestController
@RequestMapping("/api/incidents")
public class IncidentController {

    private final IncidentService service;
    private final HubProperties properties;

    public IncidentController(IncidentService service, HubProperties properties) {
        this.service = service;
        this.properties = properties;
    }

    @GetMapping("/{id}")
    public Map<String, Object> get(@RequestHeader(value = "Authorization", required = false) String auth,
                                   @PathVariable long id) {
        Tokens.requireBearer(auth, properties.adminToken());
        Incident i = load(id);
        List<String> ids = service.ids(i);
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("id", i.getId());
        out.put("service", i.getService());
        out.put("type", i.getType());
        out.put("status", i.getStatus());
        out.put("occurrences", i.getOccurrences());
        out.put("affectedCount", i.getAffectedCheckedAt() == null ? null : ids.size());
        out.put("affectedIds", ids);
        out.put("snapshotVersion", i.getSnapshotVersion());
        out.put("note", i.getNote());
        out.put("aiSummary", i.getAiSummary());
        out.put("aiCauses", i.getAiCauses());
        out.put("analysis", i.getAnalysis());
        return out;
    }

    @PostMapping("/{id}/approve")
    public void approve(@RequestHeader(value = "Authorization", required = false) String auth,
                        @PathVariable long id, @RequestParam int snapshotVersion) {
        Tokens.requireBearer(auth, properties.adminToken());
        if (!service.approve(id, snapshotVersion, "admin-api")) {
            throw new ResponseStatusException(HttpStatus.CONFLICT, "승인할 수 없는 상태이거나 목록이 바뀌었습니다.");
        }
    }

    @PostMapping("/{id}/close")
    public void close(@RequestHeader(value = "Authorization", required = false) String auth, @PathVariable long id) {
        Tokens.requireBearer(auth, properties.adminToken());
        if (!service.close(id, "admin-api")) {
            throw new ResponseStatusException(HttpStatus.CONFLICT, "지금 상태에서는 닫을 수 없습니다.");
        }
    }

    @GetMapping(value = "/{id}/report", produces = "text/markdown;charset=UTF-8")
    public String report(@RequestHeader(value = "Authorization", required = false) String auth, @PathVariable long id) {
        Tokens.requireBearer(auth, properties.adminToken());
        return service.report(load(id));
    }

    private Incident load(long id) {
        return service.find(id).orElseThrow(() -> new ResponseStatusException(HttpStatus.NOT_FOUND));
    }
}
