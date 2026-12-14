package com.norbertfila.hashtune.repository.fingerprint;

import static org.assertj.core.api.Assertions.assertThat;

import com.norbertfila.hashtune.entity.fingerprint.FingerprintOccurrence;
import com.norbertfila.hashtune.telemetry.PipelineTelemetry;
import java.nio.file.Path;
import java.util.List;
import java.util.UUID;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.boot.test.context.TestConfiguration;
import org.springframework.boot.test.context.runner.ApplicationContextRunner;
import org.springframework.core.io.ClassPathResource;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DataSourceTransactionManager;
import org.springframework.jdbc.datasource.DriverManagerDataSource;
import org.springframework.jdbc.datasource.init.ResourceDatabasePopulator;
import org.springframework.transaction.annotation.EnableTransactionManagement;

class FingerprintStorageConfigurationTest {
    @TestConfiguration(proxyBeanMethods = false)
    @EnableTransactionManagement(proxyTargetClass = true)
    static class Transactions {}

    @Test
    void createsReopensAndRejectsAnUnpairedVolume(@TempDir Path path) {
        var source = new DriverManagerDataSource(
                "jdbc:h2:mem:" + UUID.randomUUID() + ";MODE=PostgreSQL;DB_CLOSE_DELAY=-1", "sa", "");
        var jdbc = new JdbcTemplate(source);
        new ResourceDatabasePopulator(
                        new ClassPathResource("db/migration/V22__create_fingerprint_projection.sql"),
                        new ClassPathResource("fingerprint-test.sql"))
                .execute(source);
        jdbc.execute("CREATE TABLE tracks(id UUID PRIMARY KEY,status VARCHAR(32))");
        UUID track = UUID.randomUUID();
        jdbc.update("INSERT INTO tracks VALUES (?, 'UPLOADED')", track);
        var runner = new ApplicationContextRunner()
                .withUserConfiguration(Transactions.class, FingerprintStorageConfiguration.class)
                .withBean(JdbcTemplate.class, () -> jdbc)
                .withBean(PipelineTelemetry.class, () -> PipelineTelemetry.NOOP)
                .withBean(DataSourceTransactionManager.class, () -> new DataSourceTransactionManager(source))
                .withBean(FingerprintProfileIdProvider.class, () -> () -> "test-profile");
        var catalog = runner.withPropertyValues("app.fingerprints.path=" + path);
        catalog.run(context -> assertThat(context).hasSingleBean(FingerprintRepository.class));
        UUID generation = jdbc.queryForObject("SELECT generation FROM fingerprint_generation", UUID.class);
        // Simulate interruption between RocksDB creation and committing the SQL generation.
        jdbc.update("DELETE FROM fingerprint_generation");
        catalog.run(context -> {
            assertThat(context).hasSingleBean(FingerprintRepository.class);
            assertThat(jdbc.queryForObject("SELECT generation FROM fingerprint_generation", UUID.class))
                    .isEqualTo(generation);
            context.getBean(FingerprintRepository.class).replace(track, List.of(new FingerprintOccurrence(10, 23)));
            assertThat(jdbc.queryForObject(
                            "SELECT profile_id FROM fingerprint_index_metadata WHERE track_id=?", String.class, track))
                    .isEqualTo("test-profile");
        });
        runner.withPropertyValues("app.fingerprints.path=" + path.resolve("missing"))
                .run(context -> assertThat(context).hasFailed());
        catalog.run(context -> {
            var repo = context.getBean(FingerprintRepository.class);
            assertThat(repo.findMatches(List.of(10L))).hasSize(1);
            repo.deleteByTrackId(track);
        });
        catalog.run(context -> assertThat(
                        context.getBean(FingerprintRepository.class).countByTrackId(track))
                .isZero());
        jdbc.update("DELETE FROM fingerprint_generation");
        runner.withPropertyValues("app.fingerprints.path=" + path.resolve("other"))
                .run(context -> assertThat(context).hasFailed());
        jdbc.update("DELETE FROM fingerprint_projection");
        catalog.run(context -> assertThat(context).hasFailed());
    }
}
