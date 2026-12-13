package com.norbertfila.hashtune.telemetry;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.norbertfila.hashtune.entity.indexing.IndexingJob;
import com.norbertfila.hashtune.entity.indexing.IndexingJobStatus;
import io.micrometer.observation.ObservationRegistry;
import io.opentelemetry.api.trace.Span;
import io.opentelemetry.api.trace.SpanContext;
import io.opentelemetry.api.trace.TraceFlags;
import io.opentelemetry.api.trace.TraceState;
import io.opentelemetry.sdk.OpenTelemetrySdk;
import io.opentelemetry.sdk.trace.ReadWriteSpan;
import io.opentelemetry.sdk.trace.ReadableSpan;
import io.opentelemetry.sdk.trace.SdkTracerProvider;
import io.opentelemetry.sdk.trace.SpanProcessor;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.slf4j.MDC;

class ExecutionTraceTest {
    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void createsIndependentLinkedTraceAndRestoresWorkerContextAfterFailure(boolean fatal) {
        List<ReadableSpan> finished = new ArrayList<>();
        SpanProcessor processor = new SpanProcessor() {
            @Override
            public void onStart(io.opentelemetry.context.Context parent, ReadWriteSpan span) {}

            @Override
            public boolean isStartRequired() {
                return false;
            }

            @Override
            public void onEnd(ReadableSpan span) {
                finished.add(span);
            }

            @Override
            public boolean isEndRequired() {
                return true;
            }
        };
        try (var provider =
                SdkTracerProvider.builder().addSpanProcessor(processor).build()) {
            var otel = OpenTelemetrySdk.builder().setTracerProvider(provider).build();
            var trace = new ExecutionTrace(otel, ObservationRegistry.create());
            String traceId = "12345678901234567890123456789012";
            String spanId = "1234567890123456";
            Span parent =
                    Span.wrap(SpanContext.create(traceId, spanId, TraceFlags.getSampled(), TraceState.getDefault()));
            Instant now = Instant.now();
            IndexingJob job = new IndexingJob(
                    UUID.randomUUID(),
                    UUID.randomUUID(),
                    IndexingJobStatus.PROCESSING,
                    10,
                    1,
                    null,
                    null,
                    now,
                    now,
                    null,
                    null,
                    UUID.randomUUID(),
                    now,
                    now,
                    "00-" + traceId + "-" + spanId + "-01");
            MDC.put("existing", "preserved");
            try (var scope = parent.makeCurrent()) {
                assertThatThrownBy(() -> trace.run(job, () -> {
                            assertThat(MDC.get("execution_id"))
                                    .isEqualTo(job.executionId().toString());
                            assertThat(Span.current().getSpanContext().getTraceId())
                                    .isNotEqualTo(traceId);
                            if (fatal) throw new OutOfMemoryError("simulated failure");
                            throw new IllegalStateException("test failure");
                        }))
                        .isInstanceOf(fatal ? OutOfMemoryError.class : IllegalStateException.class);
                assertThat(Span.current().getSpanContext().getTraceId()).isEqualTo(traceId);
            } finally {
                assertThat(MDC.get("existing")).isEqualTo("preserved");
                assertThat(MDC.get("execution_id")).isNull();
                MDC.clear();
            }
            assertThat(finished).hasSize(1);
            assertThat(finished.getFirst()
                            .toSpanData()
                            .getLinks()
                            .getFirst()
                            .getSpanContext()
                            .getTraceId())
                    .isEqualTo(traceId);
            assertThat(finished.getFirst().toSpanData().getStatus().getStatusCode())
                    .isEqualTo(io.opentelemetry.api.trace.StatusCode.ERROR);
        }
    }
}
