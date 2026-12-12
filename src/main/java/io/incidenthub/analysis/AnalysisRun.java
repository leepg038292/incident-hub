package io.incidenthub.analysis;

import jakarta.persistence.*;

import java.time.Instant;

/** 원인 분석 한 번의 기록. 장애 상태와 따로 관리한다. 비교(정확도, 토큰, 시간)에 쓴다. */
@Entity
@Table(name = "analysis_run")
public class AnalysisRun {

    @Id
    @GeneratedValue(strategy = GenerationType.IDENTITY)
    Long id;

    Long incidentId;
    boolean failed;
    int rounds;
    int calls;
    long inputTokens;
    long outputTokens;
    Instant startedAt;
    Instant finishedAt;

    /** 가설, 반박 조건, 판정, 근거 (JSON) */
    @Lob
    String findings;
}
