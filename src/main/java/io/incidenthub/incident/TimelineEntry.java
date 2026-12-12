package io.incidenthub.incident;

import jakarta.persistence.*;

import java.time.Instant;

@Entity
@Table(name = "timeline")
public class TimelineEntry {

    @Id
    @GeneratedValue(strategy = GenerationType.IDENTITY)
    private Long id;
    private Long incidentId;
    private Instant at;
    private String actor;

    @Column(length = 1000)
    private String message;

    protected TimelineEntry() {
    }

    TimelineEntry(Long incidentId, String actor, String message) {
        this.incidentId = incidentId;
        this.at = Instant.now();
        this.actor = actor;
        this.message = message.length() > 1000 ? message.substring(0, 1000) : message;
    }

    public Instant getAt() { return at; }
    public String getActor() { return actor; }
    public String getMessage() { return message; }
}
