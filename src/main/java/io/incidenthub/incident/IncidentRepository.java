package io.incidenthub.incident;

import jakarta.persistence.LockModeType;
import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.Lock;
import org.springframework.data.jpa.repository.Query;

import java.time.Instant;
import java.util.List;
import java.util.Optional;

public interface IncidentRepository extends JpaRepository<Incident, Long> {

    @Lock(LockModeType.PESSIMISTIC_WRITE)
    @Query("select i from Incident i where i.id = :id")
    Optional<Incident> lockById(Long id);

    @Lock(LockModeType.PESSIMISTIC_WRITE)
    @Query("select i from Incident i where i.openKey = :openKey")
    Optional<Incident> lockByOpenKey(String openKey);

    @Query("select i.id from Incident i where i.nextRunAt <= :now and "
            + "(i.status in ('RECEIVED','ASSESSING','RECOVERING','VERIFYING') "
            + " or (i.status = 'AWAITING_APPROVAL' and i.reassess = true)) order by i.nextRunAt limit 20")
    List<Long> due(Instant now);

    @Query("select i.id from Incident i where i.aiDone is null and i.detail is not null "
            + "and i.status <> 'RESOLVED' order by i.id limit 5")
    List<Long> unanalyzed();

    @Query("select i.id from Incident i where i.boardDirty = true order by i.id limit 20")
    List<Long> dirtyBoards();
}
