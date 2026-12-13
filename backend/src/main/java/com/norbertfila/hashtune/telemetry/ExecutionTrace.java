package com.norbertfila.hashtune.telemetry;

import com.norbertfila.hashtune.entity.indexing.IndexingJob;
import io.micrometer.observation.Observation;
import io.micrometer.observation.ObservationRegistry;
import io.opentelemetry.api.OpenTelemetry;
import io.opentelemetry.api.trace.Span;
import io.opentelemetry.api.trace.SpanContext;
import io.opentelemetry.api.trace.TraceFlags;
import io.opentelemetry.api.trace.TraceState;
import io.opentelemetry.context.Scope;
import java.util.Map;
import org.slf4j.MDC;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.core.env.Environment;
import org.springframework.stereotype.Component;

@lombok.extern.slf4j.Slf4j
@Component
public class ExecutionTrace {
    private final OpenTelemetry telemetry;
    private final ObservationRegistry observations;
    private boolean enabled = true;

    @Autowired
    public ExecutionTrace(
            ObjectProvider<OpenTelemetry> telemetry, ObservationRegistry observations, Environment environment) {
        this(telemetry.getIfAvailable(OpenTelemetry::noop), observations);
        enabled = environment.getProperty("app.telemetry.enabled", Boolean.class, true);
    }

    public ExecutionTrace(OpenTelemetry telemetry, ObservationRegistry observations) {
        this.telemetry = telemetry;
        this.observations = observations;
    }

    public static String capture() {
        SpanContext context = Span.current().getSpanContext();
        return context.isValid()
                ? "00-" + context.getTraceId() + "-" + context.getSpanId() + "-"
                        + context.getTraceFlags().asHex()
                : null;
    }

    public void run(IndexingJob job, Runnable work) {
        if (!enabled) {
            work.run();
            return;
        }
        var builder = telemetry
                .getTracer("hashtune")
                .spanBuilder("hashtune.indexing.attempt")
                .setNoParent()
                .setAttribute("job_id", job.id().toString())
                .setAttribute("track_id", job.trackId().toString())
                .setAttribute("execution_id", job.executionId().toString())
                .setAttribute("attempt", job.attempts());
        String source = job.sourceTraceparent();
        if (source != null && source.matches("00-[0-9a-f]{32}-[0-9a-f]{16}-[0-9a-f]{2}")) {
            SpanContext link = SpanContext.createFromRemoteParent(
                    source.substring(3, 35),
                    source.substring(36, 52),
                    TraceFlags.fromHex(source, 53),
                    TraceState.getDefault());
            if (link.isValid()) builder.addLink(link);
        }
        Span span = builder.startSpan();
        Map<String, String> previousMdc = MDC.getCopyOfContextMap();
        Observation.Scope previousObservation = observations.getCurrentObservationScope();
        observations.setCurrentObservationScope(null);
        try (Scope ignored = span.makeCurrent()) {
            MDC.put("traceId", span.getSpanContext().getTraceId());
            MDC.put("spanId", span.getSpanContext().getSpanId());
            MDC.put("job_id", job.id().toString());
            MDC.put("track_id", job.trackId().toString());
            MDC.put("execution_id", job.executionId().toString());
            MDC.put("attempt", Integer.toString(job.attempts()));
            work.run();
        } catch (RuntimeException | Error failure) {
            log.atError()
                    .addKeyValue("event", "indexing.aborted")
                    .setCause(failure)
                    .log("Indexing execution aborted before lifecycle completion");
            span.recordException(failure);
            span.setStatus(io.opentelemetry.api.trace.StatusCode.ERROR);
            throw failure;
        } finally {
            observations.setCurrentObservationScope(previousObservation);
            if (previousMdc == null) MDC.clear();
            else MDC.setContextMap(previousMdc);
            span.end();
        }
    }

    public static void failure(Throwable failure) {
        Span.current().recordException(failure);
        Span.current().setStatus(io.opentelemetry.api.trace.StatusCode.ERROR);
    }
}
