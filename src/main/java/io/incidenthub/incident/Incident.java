package io.incidenthub.incident;

import jakarta.persistence.*;

import java.time.Instant;

@Entity
@Table(name = "incident")
public class Incident {

    @Id
    @GeneratedValue(strategy = GenerationType.IDENTITY)
    Long id;

    String service;

    @Column(name = "incident_type")
    String type;

    /** 열려 있는 동안만 값이 있다. 유니크 제약으로 같은 장애가 두 건 생기지 않는다. */
    @Column(name = "open_key", unique = true, length = 600)
    String openKey;

    @Enumerated(EnumType.STRING)
    @Column(length = 30)
    IncidentStatus status;

    Instant firstSeen;
    Instant lastSeen;
    int occurrences;

    @Column(length = 4000)
    String detail;

    /** 알림이 직접 준 조회 조건 (JSON) */
    @Column(length = 2000)
    String alertConditions;

    /** 마지막 조회에 실제로 쓴 조건 (JSON). 복구와 확인은 이 조건을 그대로 쓴다. */
    @Column(length = 2000)
    String conditions;

    @Lob
    String affectedIds;

    /** 영향 건 목록이 바뀔 때마다 올라간다. 승인은 이 번호에 묶인다. */
    int snapshotVersion;
    Instant affectedCheckedAt;

    boolean reassess;
    int attempts;
    Instant nextRunAt;

    String approvedBy;
    Instant approvedAt;
    String requestId;

    @Column(length = 500)
    String note;

    String slackTs;
    boolean boardDirty;

    String sentryIssueId;
    /** Sentry에서 가져온 스택트레이스 */
    @Column(length = 8000)
    String trace;
    /** 대상 서비스가 남긴 요청 추적 ID */
    String traceId;
    /** 장애가 난 서버의 커밋 (Sentry release) */
    String releaseSha;
    /** 알림 직후에 찍은 DB 상태 */
    @Column(length = 3000)
    String dbState;
    /** 알림 직후에 찍은 스레드 덤프 요약 */
    @Column(length = 4000)
    String threadDump;
    /** 원인 분석 결과. 상황판에 그대로 붙인다. */
    @Column(length = 3000)
    String analysis;

    /** AI 요약을 시도했으면 true. 실패해도 다시 부르지 않는다. */
    Boolean aiDone;
    @Column(length = 300)
    String aiSummary;
    /** 원인 후보. 한 줄에 하나. */
    @Column(length = 1000)
    String aiCauses;

    protected Incident() {
    }

    static Incident open(String service, String type, String openKey, Instant at) {
        Incident incident = new Incident();
        incident.service = service;
        incident.type = type;
        incident.openKey = openKey;
        incident.status = IncidentStatus.RECEIVED;
        incident.firstSeen = at;
        incident.lastSeen = at;
        incident.nextRunAt = Instant.now();
        incident.boardDirty = true;
        return incident;
    }

    public Long getId() { return id; }
    public String getService() { return service; }
    public String getType() { return type; }
    public IncidentStatus getStatus() { return status; }
    public Instant getFirstSeen() { return firstSeen; }
    public Instant getLastSeen() { return lastSeen; }
    public int getOccurrences() { return occurrences; }
    public String getDetail() { return detail; }
    public String getConditions() { return conditions; }
    public String getAffectedIds() { return affectedIds; }
    public int getSnapshotVersion() { return snapshotVersion; }
    public Instant getAffectedCheckedAt() { return affectedCheckedAt; }
    public String getApprovedBy() { return approvedBy; }
    public String getNote() { return note; }
    public String getSlackTs() { return slackTs; }
    public String getSentryIssueId() { return sentryIssueId; }
    public String getTrace() { return trace; }
    public String getTraceId() { return traceId; }
    public String getDbState() { return dbState; }
    public String getThreadDump() { return threadDump; }
    public String getRelease() { return releaseSha; }
    public String getAnalysis() { return analysis; }
    public String getAiSummary() { return aiSummary; }
    public String getAiCauses() { return aiCauses; }
}
