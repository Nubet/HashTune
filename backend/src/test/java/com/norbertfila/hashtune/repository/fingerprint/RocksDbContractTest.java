package com.norbertfila.hashtune.repository.fingerprint;

import static org.assertj.core.api.Assertions.assertThat;

import com.norbertfila.hashtune.configuration.AudioProperties;
import com.norbertfila.hashtune.entity.fingerprint.FingerprintOccurrence;
import com.norbertfila.hashtune.service.fingerprint.FingerprintProfile;
import com.norbertfila.hashtune.telemetry.PipelineTelemetry;
import java.nio.file.Path;
import java.util.List;
import java.util.UUID;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.core.io.ClassPathResource;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DataSourceTransactionManager;
import org.springframework.jdbc.datasource.DriverManagerDataSource;
import org.springframework.jdbc.datasource.init.ResourceDatabasePopulator;
import org.springframework.transaction.support.TransactionTemplate;

class RocksDbContractTest extends FingerprintRepositoryContract {
    @TempDir
    Path path;

    private final DriverManagerDataSource source = new DriverManagerDataSource(
            "jdbc:h2:mem:" + UUID.randomUUID() + ";MODE=PostgreSQL;DB_CLOSE_DELAY=-1", "sa", "");
    private final JdbcTemplate jdbc = new JdbcTemplate(source);
    private final TransactionTemplate tx = new TransactionTemplate(new DataSourceTransactionManager(source));
    private RocksDbStore store;
    private FingerprintProjection projection;
    private RocksDbFingerprintRepository repo;

    @BeforeEach
    void setup() {
        new ResourceDatabasePopulator(new ClassPathResource("db/migration/V22__create_fingerprint_projection.sql"))
                .execute(source);
        jdbc.execute("CREATE TABLE tracks(id UUID PRIMARY KEY)");
        jdbc.execute(
                "CREATE TABLE fingerprint_index_metadata(track_id UUID PRIMARY KEY,profile_id VARCHAR(64),fingerprint_count BIGINT,indexed_at TIMESTAMP)");
        jdbc.update("INSERT INTO tracks VALUES (?), (?)", first, second);
        store = new RocksDbStore(path, "test", true);
        var index = new RocksFingerprintIndex(store);
        projection = new FingerprintProjection(jdbc, index);
        repo = new RocksDbFingerprintRepository(
                jdbc, index, projection, new FingerprintProfile(new AudioProperties()), PipelineTelemetry.NOOP);
    }

    @AfterEach
    void close() {
        store.close();
    }

    @Override
    FingerprintRepository repository() {
        var factory = new org.springframework.aop.framework.ProxyFactory(repo);
        factory.addAdvice(new org.springframework.transaction.interceptor.TransactionInterceptor(
                new DataSourceTransactionManager(source),
                new org.springframework.transaction.annotation.AnnotationTransactionAttributeSource()));
        return (FingerprintRepository) factory.getProxy();
    }

    @Test
    void replaysCommittedPayloadAndDiscardsRolledBackWrites() {
        var id = UUID.randomUUID();
        jdbc.update("INSERT INTO tracks VALUES (?)", id);
        tx.executeWithoutResult(status -> {
            repo.replace(id, List.of(new FingerprintOccurrence(7, 23)));
            status.setRollbackOnly();
        });
        assertThat(repo.countByTrackId(id)).isZero();
        jdbc.update("INSERT INTO fingerprint_projection(track_id,revision,pending) VALUES (?,1,?)", id, new byte[] {
            0, 0, 0, 7, 0, 0, 0, 23
        });
        projection.recover();
        projection.recover();
        assertThat(repo.countByTrackId(id)).isOne();
        assertThat(jdbc.queryForObject(
                        "SELECT count(*) FROM fingerprint_projection WHERE pending IS NOT NULL", Integer.class))
                .isZero();
    }
}
