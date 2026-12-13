package com.norbertfila.hashtune.repository.fingerprint;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.mock;

import com.norbertfila.hashtune.configuration.AudioProperties;
import com.norbertfila.hashtune.entity.fingerprint.FingerprintOccurrence;
import com.norbertfila.hashtune.service.fingerprint.FingerprintProfile;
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
    void comparesShadowResultsAsMultisets() {
        var track = UUID.randomUUID();
        var a = new FingerprintRepository.FingerprintMatch(7, track, 23);
        var b = new FingerprintRepository.FingerprintMatch(7, track, 46);
        assertThat(MirroredFingerprintRepository.sameMatches(List.of(a, a, b), List.of(b, a, a)))
                .isTrue();
        assertThat(MirroredFingerprintRepository.sameMatches(List.of(a, a, b), List.of(a, b, b)))
                .isFalse();
    }

    @Test
    void switchesBetweenModesAndBlocksUnsafeRollback(@TempDir Path path) {
        var source = new DriverManagerDataSource(
                "jdbc:h2:mem:" + UUID.randomUUID() + ";MODE=PostgreSQL;DB_CLOSE_DELAY=-1", "sa", "");
        var jdbc = new JdbcTemplate(source);
        new ResourceDatabasePopulator(new ClassPathResource("db/migration/V22__create_fingerprint_projection.sql"))
                .execute(source);
        jdbc.execute("CREATE TABLE tracks(id UUID PRIMARY KEY)");
        jdbc.execute(
                "CREATE TABLE fingerprint_index_metadata(track_id UUID PRIMARY KEY,profile_id VARCHAR(64),fingerprint_count BIGINT,indexed_at TIMESTAMP)");
        UUID track = UUID.randomUUID();
        UUID generation = UUID.randomUUID();
        jdbc.update("INSERT INTO tracks VALUES (?)", track);
        jdbc.update("INSERT INTO fingerprint_generation(singleton,generation) VALUES(1,?)", generation);
        var profile = new FingerprintProfile(new AudioProperties());
        try (var store = new RocksDbStore(path, profile.id() + generation, true)) {
            store.finishBuild();
        }
        var runner = new ApplicationContextRunner()
                .withUserConfiguration(Transactions.class, FingerprintStorageConfiguration.class, SqlIndexGuard.class)
                .withBean(JdbcTemplate.class, () -> jdbc)
                .withBean(DataSourceTransactionManager.class, () -> new DataSourceTransactionManager(source))
                .withBean(FingerprintProfile.class, () -> profile)
                .withBean(FingerprintRepositoryAdapter.class, () -> mock(FingerprintRepositoryAdapter.class))
                .withPropertyValues("app.fingerprints.path=" + path);
        runner.withPropertyValues("app.fingerprints.mode=SHADOW").run(context -> {
            var repo = context.getBean(FingerprintRepository.class);
            repo.replace(track, List.of(new FingerprintOccurrence(10, 23)));
            assertThat(repo.findMatches(List.of(10L))).isEmpty();
        });
        runner.withPropertyValues("app.fingerprints.mode=MIRROR").run(context -> {
            var repo = context.getBean(FingerprintRepository.class);
            assertThat(repo.findMatches(List.of(10L))).hasSize(1);
        });
        runner.withPropertyValues("app.fingerprints.mode=ROCKSDB").run(context -> {
            var repo = context.getBean(FingerprintRepository.class);
            repo.deleteByTrackId(track);
            assertThat(repo.findMatches(List.of(10L))).isEmpty();
        });
        runner.run(context -> assertThat(context).hasFailed());
        runner.withPropertyValues("app.fingerprints.mode=MIRROR")
                .run(context -> assertThat(context).hasFailed());
    }
}
