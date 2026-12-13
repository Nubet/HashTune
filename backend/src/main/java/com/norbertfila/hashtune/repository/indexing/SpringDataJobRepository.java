package com.norbertfila.hashtune.repository.indexing;

import com.norbertfila.hashtune.entity.indexing.IndexingJobEntity;
import com.norbertfila.hashtune.entity.indexing.IndexingJobStatus;
import jakarta.persistence.LockModeType;
import java.time.Instant;
import java.util.List;
import java.util.Optional;
import java.util.UUID;
import org.springframework.data.domain.Pageable;
import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.Lock;
import org.springframework.data.jpa.repository.Query;
import org.springframework.data.repository.query.Param;

interface SpringDataJobRepository extends JpaRepository<IndexingJobEntity, UUID> {
    boolean existsByTrackId(UUID trackId);

    Optional<IndexingJobEntity> findByTrackId(UUID trackId);

    boolean existsByTrackIdAndStatusIn(UUID trackId, List<IndexingJobStatus> statuses);

    @Lock(LockModeType.PESSIMISTIC_WRITE)
    @Query("""
            SELECT job FROM IndexingJobEntity job
            WHERE job.status = :status
              AND (job.nextAttemptAt IS NULL OR job.nextAttemptAt <= :now)
            ORDER BY job.createdAt ASC
            """)
    List<IndexingJobEntity> findReadyJobs(
            @Param("status") IndexingJobStatus status, @Param("now") Instant now, Pageable pageable);

    @Lock(LockModeType.PESSIMISTIC_WRITE)
    List<IndexingJobEntity> findByStatusAndStartedAtBefore(IndexingJobStatus status, Instant cutoff);
}
