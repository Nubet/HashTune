package com.norbertfila.hashtune.repository.fingerprint;

import java.nio.file.Path;
import java.util.UUID;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable;
import org.springframework.core.io.ClassPathResource;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DataSourceTransactionManager;
import org.springframework.jdbc.datasource.DriverManagerDataSource;
import org.springframework.jdbc.datasource.init.ResourceDatabasePopulator;
import org.springframework.transaction.support.TransactionTemplate;

@EnabledIfEnvironmentVariable(named = "PILOT_URL", matches = "jdbc:postgresql://127[.]0[.]0[.]1:.*")
class PilotFixtureTest {
    @Test
    void build() {
        var source = new DriverManagerDataSource(System.getenv("PILOT_URL"));
        var jdbc = new JdbcTemplate(source);
        String profile =
                jdbc.queryForObject("SELECT DISTINCT profile_id FROM fingerprint_index_metadata", String.class);
        try (var store = new RocksDbStore(Path.of(System.getenv("PILOT_DIR"), "base"), profile, true)) {
            new TransactionTemplate(new DataSourceTransactionManager(source)).executeWithoutResult(status -> {
                status.setRollbackOnly();
                new ResourceDatabasePopulator(
                                new ClassPathResource("db/migration/V22__create_fingerprint_projection.sql"))
                        .execute(source);
                jdbc.execute("SET LOCAL work_mem='128MB'");
                jdbc.execute("SET LOCAL enable_indexscan=off");
                new FingerprintBackfill(jdbc, store).build(profile, UUID.randomUUID());
            });
        }
    }
}
