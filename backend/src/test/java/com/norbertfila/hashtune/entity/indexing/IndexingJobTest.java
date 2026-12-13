package com.norbertfila.hashtune.entity.indexing;

import static org.assertj.core.api.Assertions.assertThat;

import java.time.Instant;
import java.util.UUID;
import org.junit.jupiter.api.Test;

class IndexingJobTest {
    @Test
    void confirmationAndReindexStartFreshQueueClocks() {
        Instant uploaded = Instant.parse("2026-01-01T00:00:00Z");
        IndexingJob job = new IndexingJob(
                UUID.randomUUID(),
                UUID.randomUUID(),
                IndexingJobStatus.AWAITING_CONFIRMATION,
                0,
                0,
                null,
                null,
                uploaded,
                null,
                null);
        assertThat(job.queuedAt()).isNull();

        IndexingJob confirmed = job.enqueue(uploaded.plusSeconds(600));
        assertThat(confirmed.executionId()).isEqualTo(job.executionId());
        assertThat(confirmed.queuedAt()).isEqualTo(uploaded.plusSeconds(600));

        IndexingJob reindexed = confirmed.restart(uploaded.plusSeconds(3600));
        assertThat(reindexed.executionId()).isNotEqualTo(confirmed.executionId());
        assertThat(reindexed.createdAt()).isEqualTo(uploaded);
        assertThat(reindexed.executionCreatedAt()).isEqualTo(uploaded.plusSeconds(3600));
        assertThat(reindexed.queuedAt()).isEqualTo(reindexed.executionCreatedAt());
    }
}
