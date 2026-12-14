package com.norbertfila.hashtune.telemetry;

import io.micrometer.core.instrument.Gauge;
import io.micrometer.core.instrument.MeterRegistry;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Instant;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Value;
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
    private volatile long knownRows;
    private volatile long refreshedAt;
    private volatile long rocksBytes;
    private volatile long projectionBytes;
    private volatile long pending;
    private final Path rocksDirectory;

    public CatalogMetrics(
            JdbcTemplate jdbc,
            MeterRegistry meters,
            @Value("${app.fingerprints.path:./data/fingerprints}") Path directory) {
        this.jdbc = jdbc;
        this.rocksDirectory = directory;
        Gauge.builder("hashtune.catalog.fingerprint.rocks.bytes", this, self -> self.rocksBytes)
                .description("Live RocksDB directory including WAL, manifests and logs")
                .register(meters);
        Gauge.builder("hashtune.catalog.fingerprint.projection.bytes", this, self -> self.projectionBytes)
                .description("PostgreSQL mapping, generation and recovery tables including indexes")
                .register(meters);
        Gauge.builder("hashtune.catalog.fingerprint.pending", this, self -> self.pending)
                .register(meters);
        Gauge.builder("hashtune.catalog.tracks", this, self -> self.tracks).register(meters);
        Gauge.builder("hashtune.catalog.fingerprint.known.rows", this, self -> self.knownRows)
                .description("Committed fingerprint counts from versioned index metadata; excludes legacy indexes")
                .register(meters);
        Gauge.builder("hashtune.catalog.refreshed.timestamp", this, self -> self.refreshedAt)
                .register(meters);
    }

    @Scheduled(fixedDelay = 60000, initialDelay = 1000)
    public void refresh() {
        try {
            long measuredBytes;
            try (var files = Files.list(rocksDirectory)) {
                measuredBytes = files.filter(Files::isRegularFile)
                        .mapToLong(path -> path.toFile().length())
                        .sum();
            }
            jdbc.query("""
                    SELECT (SELECT count(*) FROM tracks) AS tracks,
                        pg_total_relation_size('fingerprint_projection') + pg_total_relation_size('fingerprint_generation') AS projection_bytes,
                        (SELECT count(*) FROM fingerprint_projection WHERE pending IS NOT NULL) AS pending,
                        (SELECT COALESCE(SUM(fingerprint_count), 0) FROM fingerprint_index_metadata) AS known_rows
                    """, (org.springframework.jdbc.core.RowCallbackHandler) row -> {
                tracks = row.getLong("tracks");
                rocksBytes = measuredBytes;
                projectionBytes = row.getLong("projection_bytes");
                pending = row.getLong("pending");
                knownRows = row.getLong("known_rows");
                refreshedAt = Instant.now().getEpochSecond();
            });
        } catch (RuntimeException | IOException failure) {
            log.warn("Could not refresh fingerprint storage sizes; previous snapshot retained", failure);
        }
    }
}
