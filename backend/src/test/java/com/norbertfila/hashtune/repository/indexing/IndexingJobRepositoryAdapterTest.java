package com.norbertfila.hashtune.repository.indexing;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import com.norbertfila.hashtune.entity.indexing.IndexingJob;
import com.norbertfila.hashtune.entity.indexing.IndexingJobEntity;
import com.norbertfila.hashtune.entity.indexing.IndexingJobStatus;
import java.time.Instant;
import java.util.List;
import java.util.Optional;
import java.util.UUID;
import org.junit.jupiter.api.Test;
import org.springframework.data.domain.Pageable;

class IndexingJobRepositoryAdapterTest {
    private final SpringDataJobRepository repository = mock(SpringDataJobRepository.class);
    private final IndexingJobRepositoryAdapter adapter = new IndexingJobRepositoryAdapter(repository);

    @Test
    void persistsRetryDeadlineAndExecutionContext() {
        Instant now = Instant.now();
        IndexingJob original = new IndexingJob(
                UUID.randomUUID(), UUID.randomUUID(), IndexingJobStatus.PENDING, 0, 0, null, null, now, null, null);
        IndexingJob retry = original.fail("INDEXING_FAILED", "temporary", now, now.plusSeconds(30));
        when(repository.save(any())).thenAnswer(invocation -> invocation.getArgument(0));

        IndexingJob saved = adapter.save(retry);

        assertThat(saved).isEqualTo(retry);
        assertThat(saved.nextAttemptAt()).isEqualTo(now.plusSeconds(30));
        assertThat(saved.executionId()).isEqualTo(original.executionId());
    }

    @Test
    void claimsOnlyJobsReadyForAnotherAttempt() {
        IndexingJobEntity entity = IndexingJobEntity.builder()
                .id(UUID.randomUUID())
                .trackId(UUID.randomUUID())
                .status(IndexingJobStatus.PENDING)
                .progress(0)
                .attempts(1)
                .createdAt(Instant.now())
                .build();
        when(repository.findReadyJobs(eq(IndexingJobStatus.PENDING), any(), any(Pageable.class)))
                .thenReturn(List.of(entity));
        when(repository.save(entity)).thenReturn(entity);

        Instant cutoff = Instant.now().minusSeconds(10);
        Optional<IndexingJob> claimed = adapter.claimNextPending(cutoff);

        assertThat(entity.getStartedAt()).isAfter(cutoff);

        assertThat(claimed).isPresent().get().extracting(IndexingJob::status).isEqualTo(IndexingJobStatus.PROCESSING);
        assertThat(entity.getAttempts()).isEqualTo(2);
        verify(repository).findReadyJobs(eq(IndexingJobStatus.PENDING), eq(cutoff), any(Pageable.class));
    }

    @Test
    void recoversStaleProcessingJobsAsPending() {
        var entity = IndexingJobEntity.builder()
                .status(IndexingJobStatus.PROCESSING)
                .attempts(2)
                .build();
        var now = Instant.now();
        when(repository.findByStatusAndStartedAtBefore(IndexingJobStatus.PROCESSING, now))
                .thenReturn(java.util.List.of(entity));
        assertThat(adapter.recoverStaleProcessing(now, now)).isOne();
        assertThat(entity.getStatus()).isEqualTo(IndexingJobStatus.PENDING);
        assertThat(entity.getQueuedAt()).isEqualTo(now);
        assertThat(entity.getAttempts()).isEqualTo(2);
        assertThat(entity.getErrorCode()).isEqualTo("INDEXING_RECOVERED");
    }
}
