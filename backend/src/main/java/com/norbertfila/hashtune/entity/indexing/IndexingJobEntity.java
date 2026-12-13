package com.norbertfila.hashtune.entity.indexing;

import jakarta.persistence.Entity;
import jakarta.persistence.EnumType;
import jakarta.persistence.Enumerated;
import jakarta.persistence.Id;
import jakarta.persistence.Table;
import java.time.Instant;
import java.util.UUID;
import lombok.AllArgsConstructor;
import lombok.Builder;
import lombok.Getter;
import lombok.NoArgsConstructor;

@Entity
@Table(name = "indexing_jobs")
@Getter
@Builder
@NoArgsConstructor
@AllArgsConstructor
public class IndexingJobEntity {
    @Id
    private UUID id;

    private UUID trackId;

    @Enumerated(EnumType.STRING)
    private IndexingJobStatus status;

    private int progress;
    private int attempts;
    private String errorCode;
    private String errorMessage;
    private Instant createdAt;
    private Instant startedAt;
    private Instant finishedAt;
    private Instant nextAttemptAt;
    private UUID executionId;
    private Instant executionCreatedAt;
    private Instant queuedAt;
    private String sourceTraceparent;

    public void recover(Instant now) {
        status = IndexingJobStatus.PENDING;
        progress = 0;
        startedAt = null;
        finishedAt = null;
        nextAttemptAt = now;
        queuedAt = now;
        errorCode = "INDEXING_RECOVERED";
        errorMessage = "Recovered after the indexing worker timed out";
    }

    public void start(Instant now) {
        status = IndexingJobStatus.PROCESSING;
        progress = 10;
        attempts++;
        startedAt = now;
        if (executionId == null) executionId = UUID.randomUUID();
        finishedAt = null;
        nextAttemptAt = null;
        errorCode = null;
        errorMessage = null;
    }

    public void complete() {
        status = IndexingJobStatus.COMPLETED;
        progress = 100;
        finishedAt = Instant.now();
    }

    public void fail(String code, String message) {
        status = IndexingJobStatus.FAILED;
        errorCode = code;
        errorMessage = message;
        finishedAt = Instant.now();
    }
}
