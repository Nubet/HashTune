package com.norbertfila.hashtune.entity.indexing;

import java.time.Instant;
import java.util.UUID;

public record IndexingJob(
        UUID id,
        UUID trackId,
        IndexingJobStatus status,
        int progress,
        int attempts,
        String errorCode,
        String errorMessage,
        Instant createdAt,
        Instant startedAt,
        Instant finishedAt,
        Instant nextAttemptAt,
        UUID executionId,
        Instant executionCreatedAt,
        Instant queuedAt,
        String sourceTraceparent) {
    public IndexingJob(
            UUID id,
            UUID trackId,
            IndexingJobStatus status,
            int progress,
            int attempts,
            String errorCode,
            String errorMessage,
            Instant createdAt,
            Instant startedAt,
            Instant finishedAt,
            Instant nextAttemptAt) {
        this(
                id,
                trackId,
                status,
                progress,
                attempts,
                errorCode,
                errorMessage,
                createdAt,
                startedAt,
                finishedAt,
                nextAttemptAt,
                UUID.randomUUID(),
                createdAt,
                status == IndexingJobStatus.PENDING ? createdAt : null,
                null);
    }

    public IndexingJob(
            UUID id,
            UUID trackId,
            IndexingJobStatus status,
            int progress,
            int attempts,
            String errorCode,
            String errorMessage,
            Instant createdAt,
            Instant startedAt,
            Instant finishedAt) {
        this(id, trackId, status, progress, attempts, errorCode, errorMessage, createdAt, startedAt, finishedAt, null);
    }

    public IndexingJob enqueue(Instant now) {
        return new IndexingJob(
                id,
                trackId,
                IndexingJobStatus.PENDING,
                0,
                attempts,
                null,
                null,
                createdAt,
                null,
                null,
                null,
                executionId,
                now,
                now,
                sourceTraceparent);
    }

    public IndexingJob restart(Instant now) {
        return new IndexingJob(
                id,
                trackId,
                IndexingJobStatus.PENDING,
                0,
                0,
                null,
                null,
                createdAt,
                null,
                null,
                null,
                UUID.randomUUID(),
                now,
                now,
                null);
    }

    public IndexingJob complete(Instant now) {
        return new IndexingJob(
                id,
                trackId,
                IndexingJobStatus.COMPLETED,
                100,
                attempts,
                null,
                null,
                createdAt,
                startedAt,
                now,
                null,
                executionId,
                executionCreatedAt,
                queuedAt,
                sourceTraceparent);
    }

    public IndexingJob fail(String code, String message, Instant now, Instant retryAt) {
        return new IndexingJob(
                id,
                trackId,
                retryAt == null ? IndexingJobStatus.FAILED : IndexingJobStatus.PENDING,
                retryAt == null ? progress : 0,
                attempts,
                code,
                message,
                createdAt,
                retryAt == null ? startedAt : null,
                retryAt == null ? now : null,
                retryAt,
                executionId,
                executionCreatedAt,
                retryAt,
                sourceTraceparent);
    }
}
