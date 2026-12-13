package com.norbertfila.hashtune.telemetry;

import io.micrometer.core.instrument.Gauge;
import io.micrometer.core.instrument.MeterRegistry;
import java.time.Instant;
import lombok.extern.slf4j.Slf4j;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;

@Component
@ConditionalOnProperty(
        prefix = "app.telemetry",
        name = {"enabled", "catalog-enabled"},
        havingValue = "true")
@Slf4j
public class CatalogMetrics {
    private final JdbcTemplate jdbc;
    private volatile long tracks;
    private volatile long tableBytes;
    private volatile long indexBytes;
    private volatile long knownRows;
    private volatile long refreshedAt;

    public CatalogMetrics(JdbcTemplate jdbc, MeterRegistry meters) {
        this.jdbc = jdbc;
        Gauge.builder("hashtune.catalog.tracks", this, self -> self.tracks).register(meters);
        Gauge.builder("hashtune.catalog.fingerprint.table.bytes", this, self -> self.tableBytes)
                .register(meters);
        Gauge.builder("hashtune.catalog.fingerprint.index.bytes", this, self -> self.indexBytes)
                .register(meters);
        Gauge.builder("hashtune.catalog.fingerprint.known.rows", this, self -> self.knownRows)
                .description("Committed fingerprint counts from versioned index metadata; excludes legacy indexes")
                .register(meters);
        Gauge.builder("hashtune.catalog.refreshed.timestamp", this, self -> self.refreshedAt)
                .register(meters);
    }

    @Scheduled(fixedDelay = 60000, initialDelay = 1000)
    public void refresh() {
        try {
            jdbc.query("""
                    SELECT (SELECT count(*) FROM tracks) AS tracks, pg_relation_size('audio_fingerprints') AS table_bytes,
                        pg_indexes_size('audio_fingerprints') AS index_bytes,
                        (SELECT COALESCE(SUM(fingerprint_count), 0) FROM fingerprint_index_metadata) AS known_rows
                    """, (org.springframework.jdbc.core.RowCallbackHandler) row -> {
                tracks = row.getLong("tracks");
                tableBytes = row.getLong("table_bytes");
                indexBytes = row.getLong("index_bytes");
                knownRows = row.getLong("known_rows");
                refreshedAt = Instant.now().getEpochSecond();
            });
        } catch (RuntimeException failure) {
            log.warn("Could not refresh PostgreSQL catalog sizes; previous snapshot retained", failure);
        }
    }
}
