package com.norbertfila.hashtune.telemetry;

import com.norbertfila.hashtune.exceptions.application.ApplicationException;
import com.norbertfila.hashtune.exceptions.audio.AudioInputRejectedException;
import com.norbertfila.hashtune.exceptions.storage.StorageException;
import io.micrometer.core.instrument.LongTaskTimer;
import io.micrometer.core.instrument.MeterRegistry;
import io.micrometer.core.instrument.Timer;
import io.micrometer.core.instrument.composite.CompositeMeterRegistry;
import io.micrometer.observation.Observation;
import io.micrometer.observation.ObservationRegistry;
import jakarta.annotation.PostConstruct;
import java.util.concurrent.TimeUnit;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.slf4j.MDC;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.dao.DataAccessException;
import org.springframework.stereotype.Component;
import org.springframework.transaction.support.TransactionSynchronization;
import org.springframework.transaction.support.TransactionSynchronizationManager;

@Component
@ConditionalOnProperty(name = "app.telemetry.enabled", havingValue = "true", matchIfMissing = true)
@RequiredArgsConstructor
@Slf4j
public class PipelineTelemetry {
    public static final PipelineTelemetry NOOP =
            new PipelineTelemetry(new CompositeMeterRegistry(), ObservationRegistry.NOOP);
    private final MeterRegistry meters;
    private final ObservationRegistry observations;

    @PostConstruct
    void initializeCounters() {
        for (String outcome : new String[] {"completed", "retry", "failed"})
            meters.counter(
                    "hashtune.indexing.attempts", "operation", "index", "outcome", outcome, "traffic", "application");
        for (String outcome : new String[] {"completed", "failed"})
            meters.counter(
                    "hashtune.indexing.executions", "operation", "index", "outcome", outcome, "traffic", "application");
        meters.counter(
                "hashtune.indexing.recovered", "operation", "index", "outcome", "recovered", "traffic", "application");
    }

    public LongTaskTimer.Sample active(String operation) {
        return meters.more()
                .longTaskTimer("hashtune.pipeline.active", "operation", operation)
                .start();
    }

    @FunctionalInterface
    public interface Work<T, E extends Exception> {
        T run() throws E;
    }

    public <T, E extends Exception> T measure(String operation, String stage, Work<T, E> work) throws E {
        if (this == NOOP) return work.run();
        long start = System.nanoTime();
        String outcome = "success";
        String error = "none";
        Observation observation = Observation.createNotStarted("hashtune.pipeline.stage", observations)
                .lowCardinalityKeyValue("operation", operation)
                .lowCardinalityKeyValue("traffic", traffic(operation))
                .lowCardinalityKeyValue("stage", stage)
                .start();
        try (Observation.Scope ignored = observation.openScope()) {
            return work.run();
        } catch (Exception failure) {
            outcome = "error";
            error = errorCode(failure);
            observation.error(failure);
            throw failure;
        } finally {
            long elapsed = System.nanoTime() - start;
            Timer.builder("hashtune.pipeline.stage.duration")
                    .description("Wall time of a pipeline stage, including failed attempts")
                    .tags(
                            "operation",
                            operation,
                            "stage",
                            stage,
                            "outcome",
                            outcome,
                            "error_code",
                            error,
                            "traffic",
                            traffic(operation))
                    .register(meters)
                    .record(elapsed, TimeUnit.NANOSECONDS);
            observation.lowCardinalityKeyValue("outcome", outcome).stop();
            if (this != NOOP)
                log.atInfo()
                        .addKeyValue("event", "pipeline.stage")
                        .addKeyValue("operation", operation)
                        .addKeyValue("stage", stage)
                        .addKeyValue("outcome", outcome)
                        .addKeyValue("error_code", error)
                        .addKeyValue("duration_ms", elapsed / 1_000_000.0)
                        .log("Pipeline stage finished");
        }
    }

    public void count(String name, String operation, String outcome) {
        if (this == NOOP) return;
        meters.counter(name, "operation", operation, "outcome", outcome, "traffic", traffic(operation))
                .increment();
    }

    public void amount(String name, String operation, double value) {
        if (this == NOOP) return;
        if (Double.isFinite(value) && value >= 0)
            meters.summary(name, "operation", operation, "traffic", traffic(operation))
                    .record(value);
    }

    public void duration(String name, String outcome, long nanos) {
        if (this == NOOP) return;
        meters.timer(name, "outcome", outcome).record(Math.max(0, nanos), TimeUnit.NANOSECONDS);
    }

    public void afterCommit(Runnable work) {
        if (!TransactionSynchronizationManager.isSynchronizationActive()) {
            work.run();
            return;
        }
        TransactionSynchronizationManager.registerSynchronization(new TransactionSynchronization() {
            @Override
            public void afterCommit() {
                work.run();
            }
        });
    }

    public <T> T ingestion(
            String operation,
            long bytes,
            Work<T, RuntimeException> work,
            java.util.function.Function<T, String> outcome) {
        return request("ingestion", operation, bytes, work, outcome);
    }

    public <T> T request(
            String domain,
            String operation,
            long bytes,
            Work<T, RuntimeException> work,
            java.util.function.Function<T, String> outcome) {
        if (this == NOOP) return work.run();
        long start = System.nanoTime();
        amount("hashtune." + domain + ".file.bytes", operation, bytes);
        try {
            T result = work.run();
            String resultOutcome = outcome.apply(result);
            if (TransactionSynchronizationManager.isSynchronizationActive()) {
                TransactionSynchronizationManager.registerSynchronization(new TransactionSynchronization() {
                    @Override
                    public void afterCompletion(int status) {
                        requestResult(domain, operation, status == STATUS_COMMITTED ? resultOutcome : "error", start);
                    }
                });
            } else requestResult(domain, operation, resultOutcome, start);
            return result;
        } catch (RuntimeException failure) {
            requestResult(
                    domain,
                    operation,
                    failure instanceof ApplicationException || failure instanceof AudioInputRejectedException
                            ? "rejected"
                            : "error",
                    start);
            throw failure;
        }
    }

    private void requestResult(String domain, String operation, String outcome, long start) {
        count("hashtune." + domain + ".requests", operation, outcome);
        meters.timer(
                        "hashtune." + domain + ".duration",
                        "operation",
                        operation,
                        "outcome",
                        outcome,
                        "traffic",
                        traffic(operation))
                .record(System.nanoTime() - start, TimeUnit.NANOSECONDS);
    }

    public static String errorCode(Throwable failure) {
        for (Throwable cause = failure; cause != null; cause = cause.getCause()) {
            if (cause instanceof AudioInputRejectedException rejected) return rejected.code();
            if (cause instanceof ApplicationException application) return application.code();
            if (cause instanceof StorageException) return "STORAGE_UNAVAILABLE";
            if (cause instanceof DataAccessException) return "DATABASE_ERROR";
        }
        return "INTERNAL_ERROR";
    }

    private static String traffic(String operation) {
        return operation.startsWith("benchmark_") || "benchmark".equals(MDC.get("traffic"))
                ? "benchmark"
                : "application";
    }
}
