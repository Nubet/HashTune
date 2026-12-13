package com.norbertfila.hashtune.telemetry;

import io.micrometer.core.instrument.Gauge;
import io.micrometer.core.instrument.MeterRegistry;
import java.time.Instant;
import java.util.HashMap;
import java.util.Map;
import lombok.extern.slf4j.Slf4j;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;

@Component
@ConditionalOnProperty(name = "app.telemetry.enabled", havingValue = "true", matchIfMissing = true)
@Slf4j
public class IndexingQueueMetrics {
    private final JdbcTemplate jdbc;
    private volatile Map<String, Long> counts = Map.of();
    private volatile Instant oldestReady;
    private volatile Instant refreshedAt;
    private volatile boolean healthy;

    public IndexingQueueMetrics(JdbcTemplate jdbc, MeterRegistry meters) {
        this.jdbc = jdbc;
        for (String state :
                new String[] {"AWAITING_CONFIRMATION", "READY", "DELAYED", "PROCESSING", "COMPLETED", "FAILED"}) {
            Gauge.builder("hashtune.indexing.jobs", this, self -> self.counts.getOrDefault(state, 0L))
                    .tag("state", state)
                    .description("Database-wide job counts; use max, not sum, across replicas")
                    .register(meters);
        }
        Gauge.builder(
                        "hashtune.indexing.oldest.ready.seconds",
                        this,
                        self -> self.oldestReady == null
                                ? 0
                                : Math.max(
                                        0,
                                        java.time.Duration.between(self.oldestReady, Instant.now())
                                                .toSeconds()))
                .register(meters);
        Gauge.builder("hashtune.indexing.queue.collection.success", this, self -> self.healthy ? 1 : 0)
                .register(meters);
        Gauge.builder(
                        "hashtune.indexing.queue.refreshed.timestamp",
                        this,
                        self -> self.refreshedAt == null ? 0 : self.refreshedAt.getEpochSecond())
                .register(meters);
    }

    @Scheduled(fixedDelayString = "${app.telemetry.queue-refresh-ms:10000}", initialDelay = 10000)
    public void refresh() {
        try {
            Instant now = Instant.now();
            Map<String, Long> snapshot = new HashMap<>();
            Instant[] oldest = {null};
            jdbc.query(
                    """
                    SELECT CASE WHEN status = 'PENDING' THEN
                        CASE WHEN next_attempt_at > ? THEN 'DELAYED' ELSE 'READY' END
                        ELSE status END AS state, COUNT(*) AS total, MIN(queued_at) AS oldest
                    FROM indexing_jobs GROUP BY state
                    """,
                    result -> {
                        String state = result.getString("state");
                        snapshot.put(state, result.getLong("total"));
                        if (state.equals("READY") && result.getTimestamp("oldest") != null)
                            oldest[0] = result.getTimestamp("oldest").toInstant();
                    },
                    java.sql.Timestamp.from(now));
            counts = Map.copyOf(snapshot);
            oldestReady = oldest[0];
            refreshedAt = now;
            healthy = true;
        } catch (RuntimeException failure) {
            healthy = false;
            log.warn("Could not refresh indexing queue metrics", failure);
        }
    }
}
