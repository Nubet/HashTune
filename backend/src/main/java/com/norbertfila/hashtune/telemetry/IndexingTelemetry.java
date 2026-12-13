package com.norbertfila.hashtune.telemetry;

import com.norbertfila.hashtune.entity.indexing.IndexingJob;
import lombok.extern.slf4j.Slf4j;

@Slf4j
public final class IndexingTelemetry {
    private IndexingTelemetry() {}

    public static void event(String event, IndexingJob job, Exception failure) {
        var builder = failure == null ? log.atInfo() : event.equals("indexing.failed") ? log.atError() : log.atWarn();
        builder.addKeyValue("event", event)
                .addKeyValue("job_id", job.id())
                .addKeyValue("track_id", job.trackId())
                .addKeyValue("execution_id", job.executionId())
                .addKeyValue("attempt", job.attempts())
                .addKeyValue("next_attempt_at", job.nextAttemptAt());
        if (failure != null) builder.addKeyValue("error_code", job.errorCode()).setCause(failure);
        builder.log("Indexing lifecycle");
    }
}
