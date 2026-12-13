package com.norbertfila.hashtune.telemetry;

import com.norbertfila.hashtune.entity.indexing.IndexingJob;
import lombok.extern.slf4j.Slf4j;

@Slf4j
public final class IndexingTelemetry {
    private IndexingTelemetry() {}

    public static void completed(IndexingJob job, long durationMs, int fingerprints, long started) {
        log.atInfo()
                .addKeyValue("event", "indexing.completed")
                .addKeyValue("audio_duration_ms", durationMs)
                .addKeyValue("fingerprint_count", fingerprints)
                .addKeyValue("fingerprints_per_audio_second", durationMs > 0 ? fingerprints * 1000.0 / durationMs : 0)
                .addKeyValue("processing_duration_ms", (System.nanoTime() - started) / 1e6)
                .addKeyValue(
                        "queue_duration_ms",
                        job.queuedAt() == null || job.startedAt() == null
                                ? null
                                : java.time.Duration.between(job.queuedAt(), job.startedAt())
                                        .toMillis())
                .log("Indexing committed");
    }

    public static void event(String event, IndexingJob job, Exception failure) {
        var builder = failure == null ? log.atInfo() : event.equals("indexing.failed") ? log.atError() : log.atWarn();
        builder.addKeyValue("event", event).addKeyValue("next_attempt_at", job.nextAttemptAt());
        if (org.slf4j.MDC.get("job_id") == null) {
            builder.addKeyValue("job_id", job.id())
                    .addKeyValue("track_id", job.trackId())
                    .addKeyValue("execution_id", job.executionId())
                    .addKeyValue("attempt", job.attempts());
        }
        if (failure != null) builder.addKeyValue("error_code", job.errorCode()).setCause(failure);
        builder.log("Indexing lifecycle");
    }
}
