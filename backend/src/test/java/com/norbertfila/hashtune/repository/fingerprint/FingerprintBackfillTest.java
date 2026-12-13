package com.norbertfila.hashtune.repository.fingerprint;

import static org.assertj.core.api.Assertions.assertThat;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.UUID;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.core.io.ClassPathResource;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DataSourceTransactionManager;
import org.springframework.jdbc.datasource.DriverManagerDataSource;
import org.springframework.jdbc.datasource.init.ResourceDatabasePopulator;
import org.springframework.transaction.support.TransactionTemplate;

@EnabledIfEnvironmentVariable(named = "FINGERPRINT_REHEARSAL_URL", matches = "jdbc:postgresql:.*")
class FingerprintBackfillTest {
    @Test
    void verifiesAnIsolatedSqlCopy(@TempDir Path path) throws Exception {
        var source = new DriverManagerDataSource(System.getenv("FINGERPRINT_REHEARSAL_URL"));
        var jdbc = new JdbcTemplate(source);
        var tx = new TransactionTemplate(new DataSourceTransactionManager(source));
        var profile = jdbc.queryForObject("SELECT DISTINCT profile_id FROM fingerprint_index_metadata", String.class);
        var generation = UUID.randomUUID();
        try (var store = new RocksDbStore(path, profile + generation, true)) {
            tx.executeWithoutResult(status -> {
                status.setRollbackOnly();
                new ResourceDatabasePopulator(
                                new ClassPathResource("db/migration/V22__create_fingerprint_projection.sql"))
                        .execute(source);
                new FingerprintBackfill(jdbc, store).build(profile, generation);
            });
        }
        try (var store = new RocksDbStore(path, profile + generation, false)) {
            var index = new RocksFingerprintIndex(store);
            com.norbertfila.hashtune.service.fingerprint.RecognitionReplay.compare(jdbc, index::findMatches);
            jdbc.query(
                    "SELECT track_id,fingerprint_count FROM fingerprint_index_metadata",
                    (org.springframework.jdbc.core.RowCallbackHandler) row -> {
                        assertThat(index.count(row.getObject(1, UUID.class))).isEqualTo(row.getLong(2));
                    });
        }
        try (var files = Files.list(path)) {
            System.out.println("Index bytes including WAL: "
                    + files.mapToLong(p -> p.toFile().length()).sum());
        }
    }
}
