package io.incidenthub.alert;

import io.incidenthub.config.HubProperties;
import io.incidenthub.config.Tokens;
import io.incidenthub.incident.IncidentService;
import io.incidenthub.connector.Connectors;
import org.springframework.http.HttpStatus;
import org.springframework.web.bind.annotation.*;
import org.springframework.web.server.ResponseStatusException;

import java.util.Map;

/** 알림은 저장만 하고 바로 응답한다. 조회와 메시지 전송은 뒤에서 한다. */
@RestController
public class AlertController {

    private final IncidentService incidents;
    private final HubProperties properties;

    private final Connectors connectors;

    public AlertController(IncidentService incidents, HubProperties properties, Connectors connectors) {
        this.connectors = connectors;
        this.incidents = incidents;
        this.properties = properties;
    }

    @PostMapping("/alerts")
    @ResponseStatus(HttpStatus.ACCEPTED)
    public Map<String, Long> receive(@RequestHeader(value = "Authorization", required = false) String authorization,
                                     @RequestBody AlertRequest alert) {
        Tokens.requireBearer(authorization, properties.alertToken());
        require(alert.service(), "service", 100);
        require(alert.type(), "type", 50);
        require(alert.dedupKey(), "dedupKey", 200);
        if (!connectors.services().contains(alert.service())) {
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "등록되지 않은 서비스입니다: " + alert.service());
        }
        return Map.of("incidentId", incidents.receive(alert));
    }

    private void require(String value, String name, int max) {
        if (value == null || value.isBlank() || value.length() > max || value.contains("|")) {
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST, name + " 값이 잘못됐습니다.");
        }
    }
}
