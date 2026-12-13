package com.norbertfila.hashtune.telemetry;

import com.norbertfila.hashtune.exceptions.application.ApplicationException;
import com.norbertfila.hashtune.exceptions.audio.AudioInputRejectedException;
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

    public <T, E extends Exception> T measure(String operation, PipelineStage stage, Work<T, E> work) throws E {
        return measure(operation, stage.name().toLowerCase(java.util.Locale.ROOT), work);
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
        } catch (Exception | Error failure) {
            outcome = "error";
            error = TelemetryErrorClassifier.errorCode(failure);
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
            var stageLog = outcome.equals("error")
                    ? log.atWarn()
                    : "benchmark".equals(traffic(operation)) ? log.atInfo() : log.atDebug();
            stageLog.addKeyValue("event", "pipeline.stage")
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
        try (var id = MDC.putCloseable(
                        "ingestion_id", java.util.UUID.randomUUID().toString());
                var traffic = MDC.putCloseable("traffic", operation.equals("seed") ? "seed" : "application")) {
            return request("ingestion", operation, bytes, work, outcome);
        }
    }

    public <T> T request(
            String domain,
            String operation,
            long bytes,
            Work<T, RuntimeException> work,
            java.util.function.Function<T, String> outcome) {
        if (this == NOOP) return work.run();
        long start = System.nanoTime();
        var lifecycle = RequestLifecycle.begin(domain, operation, bytes);
        amount("hashtune." + domain + ".file.bytes", operation, bytes);
        try {
            T result = work.run();
            String resultOutcome = outcome.apply(result);
            if (TransactionSynchronizationManager.isSynchronizationActive()) {
                TransactionSynchronizationManager.registerSynchronization(new TransactionSynchronization() {
                    @Override
                    public void afterCompletion(int status) {
                        lifecycle.finish(
                                status == STATUS_COMMITTED ? resultOutcome : "error",
                                status == STATUS_COMMITTED ? "none" : "TRANSACTION_ROLLBACK");
                        requestResult(domain, operation, status == STATUS_COMMITTED ? resultOutcome : "error", start);
                    }
                });
            } else {
                lifecycle.finish(resultOutcome, "none");
                requestResult(domain, operation, resultOutcome, start);
            }
            return result;
        } catch (RuntimeException | Error failure) {
            lifecycle.finish(
                    failure instanceof ApplicationException || failure instanceof AudioInputRejectedException
                            ? "rejected"
                            : "error",
                    TelemetryErrorClassifier.errorCode(failure));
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

    private static String traffic(String operation) {
        if ("seed".equals(operation) || "seed".equals(MDC.get("traffic"))) return "seed";
        return operation.startsWith("benchmark_") || "benchmark".equals(MDC.get("traffic"))
                ? "benchmark"
                : "application";
    }
}
