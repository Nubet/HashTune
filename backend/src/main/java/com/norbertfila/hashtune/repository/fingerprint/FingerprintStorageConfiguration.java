package com.norbertfila.hashtune.repository.fingerprint;

import com.norbertfila.hashtune.service.fingerprint.FingerprintProfile;
import java.nio.file.Path;
import java.util.UUID;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.autoconfigure.condition.ConditionalOnExpression;
import org.springframework.boot.sql.init.dependency.DependsOnDatabaseInitialization;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.context.annotation.Primary;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;

@Configuration(proxyBeanMethods = false)
@ConditionalOnExpression("!'${app.fingerprints.mode:postgres}'.equalsIgnoreCase('postgres')")
class FingerprintStorageConfiguration {
    enum Mode {
        SHADOW,
        MIRROR,
        ROCKSDB
    }

    @Bean
    @DependsOnDatabaseInitialization
    RocksDbStore rocksDbStore(
            JdbcTemplate jdbc,
            PlatformTransactionManager manager,
            FingerprintProfile profile,
            @Value("${app.fingerprints.path}") Path path,
            @Value("${app.fingerprints.mode}") Mode mode,
            @Value("${app.fingerprints.initialize:false}") boolean initialize) {
        if (initialize && mode != Mode.SHADOW) throw new IllegalStateException("Initialize in shadow mode first");
        UUID generation = initialize
                ? UUID.randomUUID()
                : jdbc.queryForObject("SELECT generation FROM fingerprint_generation WHERE singleton=1", UUID.class);
        var store = new RocksDbStore(path, profile.id() + generation, initialize);
        try {
            if (initialize)
                new TransactionTemplate(manager)
                        .executeWithoutResult(
                                status -> new FingerprintBackfill(jdbc, store).build(profile.id(), generation));
            if (mode != Mode.ROCKSDB
                    && Boolean.TRUE.equals(jdbc.queryForObject(
                            "SELECT rocks_only FROM fingerprint_generation WHERE singleton=1", Boolean.class)))
                throw new IllegalStateException("SQL fingerprint data is no longer authoritative");
            return store;
        } catch (RuntimeException | Error failure) {
            store.close();
            throw failure;
        }
    }

    @Bean
    RocksFingerprintIndex rocksFingerprintIndex(RocksDbStore store) {
        return new RocksFingerprintIndex(store);
    }

    @Bean
    FingerprintProjection fingerprintProjection(JdbcTemplate jdbc, RocksFingerprintIndex index) {
        var projection = new FingerprintProjection(jdbc, index);
        projection.recover();
        projection.verifyRevisions();
        return projection;
    }

    @Bean
    @Primary
    FingerprintRepository activeFingerprintRepository(
            FingerprintRepositoryAdapter sql,
            JdbcTemplate jdbc,
            RocksFingerprintIndex index,
            FingerprintProfile profile,
            FingerprintProjection projection,
            @Value("${app.fingerprints.mode}") Mode mode) {
        var rocks = new RocksDbFingerprintRepository(jdbc, index, projection, profile);
        return mode == Mode.ROCKSDB
                ? rocks
                : new MirroredFingerprintRepository(sql, rocks, projection, mode == Mode.SHADOW);
    }
}
