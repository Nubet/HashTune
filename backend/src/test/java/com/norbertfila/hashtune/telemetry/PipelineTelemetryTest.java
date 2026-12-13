package com.norbertfila.hashtune.telemetry;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import io.micrometer.observation.ObservationRegistry;
import java.io.IOException;
import org.junit.jupiter.api.Test;
import org.springframework.transaction.support.TransactionSynchronization;
import org.springframework.transaction.support.TransactionSynchronizationManager;

class PipelineTelemetryTest {
    private final SimpleMeterRegistry meters = new SimpleMeterRegistry();
    private final PipelineTelemetry telemetry = new PipelineTelemetry(meters, ObservationRegistry.create());

    @Test
    void isolatesBenchmarkStagesFromApplicationTraffic() {
        telemetry.measure("recognize", "lookup", () -> "application");
        try (var traffic = org.slf4j.MDC.putCloseable("traffic", "benchmark")) {
            telemetry.measure("recognize", "lookup", () -> "benchmark");
        }
        assertThat(meters.get("hashtune.pipeline.stage.duration")
                        .tag("traffic", "application")
                        .timer()
                        .count())
                .isEqualTo(1);
        assertThat(meters.get("hashtune.pipeline.stage.duration")
                        .tag("traffic", "benchmark")
                        .timer()
                        .count())
                .isEqualTo(1);
        assertThat(org.slf4j.MDC.get("traffic")).isNull();
    }

    @Test
    void recordsFailedStagesAndPreservesOriginalException() {
        IOException failure = new IOException("broken stream");
        assertThatThrownBy(() -> telemetry.measure("index", "audio_spool", () -> {
                    throw failure;
                }))
                .isSameAs(failure);
        assertThat(meters.get("hashtune.pipeline.stage.duration")
                        .tag("outcome", "error")
                        .timer()
                        .count())
                .isEqualTo(1);
        assertThat(meters.get("hashtune.pipeline.stage.duration")
                        .tag("stage", "audio_spool")
                        .timer()
                        .totalTime(java.util.concurrent.TimeUnit.NANOSECONDS))
                .isPositive();
    }

    @Test
    void recordsFatalRequestFailureAndRethrowsIt() {
        var failure = new AssertionError("request failed");
        assertThatThrownBy(() -> telemetry.request(
                        "recognition",
                        "recognize",
                        1,
                        () -> {
                            throw failure;
                        },
                        result -> "matched"))
                .isSameAs(failure);
        assertThat(meters.get("hashtune.recognition.requests")
                        .tag("outcome", "error")
                        .counter()
                        .count())
                .isEqualTo(1);
        assertThat(meters.get("hashtune.recognition.duration")
                        .tag("outcome", "error")
                        .timer()
                        .count())
                .isEqualTo(1);
    }

    @Test
    void fatalStageFailureIsNeverReportedAsSuccess() {
        var failure = new OutOfMemoryError("simulated failure");
        assertThatThrownBy(() -> telemetry.measure("index", "fft", () -> {
                    throw failure;
                }))
                .isSameAs(failure);
        assertThat(meters.get("hashtune.pipeline.stage.duration")
                        .tag("outcome", "error")
                        .timer()
                        .count())
                .isEqualTo(1);
        assertThat(meters.find("hashtune.pipeline.stage.duration")
                        .tag("outcome", "success")
                        .timer())
                .isNull();
    }

    @Test
    void doesNotReportAcceptedUploadOrPersistedRowsOnRollback() {
        TransactionSynchronizationManager.initSynchronization();
        try {
            telemetry.ingestion("import", 100, () -> "accepted", value -> value);
            telemetry.afterCommit(() -> telemetry.amount("hashtune.fingerprint.persisted", "index", 1000));
            assertThat(meters.find("hashtune.ingestion.requests").counter()).isNull();
            for (var callback : TransactionSynchronizationManager.getSynchronizations())
                callback.afterCompletion(TransactionSynchronization.STATUS_ROLLED_BACK);
            assertThat(meters.get("hashtune.ingestion.requests")
                            .tag("outcome", "error")
                            .counter()
                            .count())
                    .isEqualTo(1);
            assertThat(meters.find("hashtune.fingerprint.persisted").summary()).isNull();
        } finally {
            TransactionSynchronizationManager.clearSynchronization();
        }
    }

    @Test
    void committedImportIsCountedExactlyOnce() {
        TransactionSynchronizationManager.initSynchronization();
        try {
            telemetry.ingestion("import", 100, () -> "accepted", value -> value);
            for (var callback : TransactionSynchronizationManager.getSynchronizations()) {
                callback.afterCommit();
                callback.afterCompletion(TransactionSynchronization.STATUS_COMMITTED);
            }
            assertThat(meters.get("hashtune.ingestion.requests")
                            .tag("outcome", "accepted")
                            .counter()
                            .count())
                    .isEqualTo(1);
        } finally {
            TransactionSynchronizationManager.clearSynchronization();
        }
    }
}
