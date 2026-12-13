package com.norbertfila.hashtune.telemetry;

import static org.assertj.core.api.Assertions.assertThat;

import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import java.sql.Timestamp;
import java.time.Instant;
import java.util.UUID;
import org.junit.jupiter.api.Test;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DriverManagerDataSource;

class IndexingQueueMetricsTest {
    @Test
    void separatesBackoffFromReadyWorkAndExposesCollectionFailures() {
        JdbcTemplate jdbc = new JdbcTemplate(new DriverManagerDataSource(
                "jdbc:h2:mem:" + UUID.randomUUID() + ";MODE=PostgreSQL;DB_CLOSE_DELAY=-1", "sa", ""));
        jdbc.execute(
                "CREATE TABLE indexing_jobs (status VARCHAR(40), next_attempt_at TIMESTAMP WITH TIME ZONE, queued_at TIMESTAMP WITH TIME ZONE)");
        jdbc.update(
                "INSERT INTO indexing_jobs VALUES ('PENDING', NULL, ?)",
                Timestamp.from(Instant.now().minusSeconds(120)));
        jdbc.update(
                "INSERT INTO indexing_jobs VALUES ('PENDING', ?, ?)",
                Timestamp.from(Instant.now().plusSeconds(120)),
                Timestamp.from(Instant.now().plusSeconds(120)));
        jdbc.update("INSERT INTO indexing_jobs VALUES ('AWAITING_CONFIRMATION', NULL, NULL)");
        SimpleMeterRegistry meters = new SimpleMeterRegistry();
        IndexingQueueMetrics metrics = new IndexingQueueMetrics(jdbc, meters);
        metrics.refresh();
        assertThat(meters.get("hashtune.indexing.jobs")
                        .tag("state", "READY")
                        .gauge()
                        .value())
                .isEqualTo(1);
        assertThat(meters.get("hashtune.indexing.jobs")
                        .tag("state", "DELAYED")
                        .gauge()
                        .value())
                .isEqualTo(1);
        assertThat(meters.get("hashtune.indexing.oldest.ready.seconds").gauge().value())
                .isGreaterThanOrEqualTo(120);
        jdbc.execute("DROP TABLE indexing_jobs");
        metrics.refresh();
        assertThat(meters.get("hashtune.indexing.queue.collection.success")
                        .gauge()
                        .value())
                .isZero();
        assertThat(meters.get("hashtune.indexing.jobs")
                        .tag("state", "READY")
                        .gauge()
                        .value())
                .isEqualTo(1);
    }
}
