package com.norbertfila.hashtune.repository.indexing;

import com.norbertfila.hashtune.entity.indexing.IndexingJob;
import com.norbertfila.hashtune.entity.indexing.IndexingJobEntity;
import com.norbertfila.hashtune.entity.indexing.IndexingJobStatus;
import java.time.Instant;
import java.util.List;
import java.util.Optional;
import java.util.UUID;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.data.domain.PageRequest;
import org.springframework.stereotype.Component;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.transaction.support.TransactionSynchronization;
import org.springframework.transaction.support.TransactionSynchronizationManager;

@Component
@RequiredArgsConstructor
@Slf4j
public class IndexingJobRepositoryAdapter implements IndexingJobRepository {
    private final SpringDataJobRepository repository;

    @Override
    public IndexingJob save(IndexingJob job) {
        IndexingJob saved = toDomain(repository.save(toEntity(job)));
        if (saved.status() == IndexingJobStatus.PENDING && saved.attempts() == 0) committed("indexing.queued", saved);
        else if (saved.status() == IndexingJobStatus.AWAITING_CONFIRMATION)
            committed("indexing.awaiting_confirmation", saved);
        return saved;
    }

    private void committed(String name, IndexingJob saved) {
        Runnable event = () -> log.atInfo()
                .addKeyValue("event", name)
                .addKeyValue("job_id", saved.id())
                .addKeyValue("track_id", saved.trackId())
                .addKeyValue("execution_id", saved.executionId())
                .addKeyValue("status", saved.status())
                .addKeyValue("attempt", saved.attempts())
                .log("Indexing state committed");
        if (TransactionSynchronizationManager.isSynchronizationActive()) {
            TransactionSynchronizationManager.registerSynchronization(new TransactionSynchronization() {
                @Override
                public void afterCommit() {
                    event.run();
                }
            });
        } else {
            event.run();
        }
    }

    @Override
    public Optional<IndexingJob> findById(UUID id) {
        return repository.findById(id).map(IndexingJobRepositoryAdapter::toDomain);
    }

    @Override
    public Optional<IndexingJob> findByTrackId(UUID trackId) {
        return repository.findByTrackId(trackId).map(IndexingJobRepositoryAdapter::toDomain);
    }

    @Override
    public boolean existsByTrackId(UUID trackId) {
        return repository.existsByTrackId(trackId);
    }

    @Override
    public boolean existsByTrackIdAndStatusIn(UUID trackId, List<IndexingJobStatus> statuses) {
        return repository.existsByTrackIdAndStatusIn(trackId, statuses);
    }

    @Override
    @Transactional
    public Optional<IndexingJob> claimNextPending(Instant now) {
        return repository.findReadyJobs(IndexingJobStatus.PENDING, now, PageRequest.of(0, 1)).stream()
                .findFirst()
                .map(job -> {
                    job.start(Instant.now());
                    return toDomain(repository.save(job));
                });
    }

    @Override
    @Transactional
    public int recoverStaleProcessing(Instant cutoff, Instant nextAttemptAt) {
        var stale = repository.findByStatusAndStartedAtBefore(IndexingJobStatus.PROCESSING, cutoff);
        for (var job : stale) {
            job.recover(nextAttemptAt);
            committed("indexing.recovered", toDomain(job));
        }
        return stale.size();
    }

    private static IndexingJobEntity toEntity(IndexingJob job) {
        return IndexingJobEntity.builder()
                .id(job.id())
                .trackId(job.trackId())
                .status(job.status())
                .progress(job.progress())
                .attempts(job.attempts())
                .errorCode(job.errorCode())
                .errorMessage(job.errorMessage())
                .createdAt(job.createdAt())
                .startedAt(job.startedAt())
                .finishedAt(job.finishedAt())
                .nextAttemptAt(job.nextAttemptAt())
                .executionId(job.executionId())
                .executionCreatedAt(job.executionCreatedAt())
                .queuedAt(job.queuedAt())
                .sourceTraceparent(
                        job.sourceTraceparent() == null
                                ? com.norbertfila.hashtune.telemetry.ExecutionTrace.capture()
                                : job.sourceTraceparent())
                .build();
    }

    private static IndexingJob toDomain(IndexingJobEntity job) {
        return new IndexingJob(
                job.getId(),
                job.getTrackId(),
                job.getStatus(),
                job.getProgress(),
                job.getAttempts(),
                job.getErrorCode(),
                job.getErrorMessage(),
                job.getCreatedAt(),
                job.getStartedAt(),
                job.getFinishedAt(),
                job.getNextAttemptAt(),
                job.getExecutionId(),
                job.getExecutionCreatedAt(),
                job.getQueuedAt(),
                job.getSourceTraceparent());
    }
}
