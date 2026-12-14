package com.norbertfila.hashtune.repository.fingerprint;

import com.norbertfila.hashtune.telemetry.PipelineTelemetry;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.UUID;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.sql.init.dependency.DependsOnDatabaseInitialization;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.jdbc.core.JdbcTemplate;

@Configuration(proxyBeanMethods = false)
class FingerprintStorageConfiguration {
    @Bean(destroyMethod = "close")
    @DependsOnDatabaseInitialization
    RocksDbStore rocksDbStore(
            JdbcTemplate jdbc, FingerprintProfileIdProvider profile, @Value("${app.fingerprints.path}") Path path) {
        var generations =
                jdbc.queryForList("SELECT generation FROM fingerprint_generation WHERE singleton=1", UUID.class);
        if (!generations.isEmpty()) {
            return new RocksDbStore(path, profile.id() + generations.getFirst(), false);
        }
        if (Boolean.TRUE.equals(jdbc.queryForObject("""
                SELECT EXISTS(SELECT 1 FROM fingerprint_projection)
                    OR EXISTS(SELECT 1 FROM fingerprint_index_metadata)
                    OR EXISTS(SELECT 1 FROM tracks WHERE status='INDEXED')
                """, Boolean.class))) {
            throw new IllegalStateException("Missing RocksDB generation for a populated catalog");
        }
        boolean create = Files.notExists(path.resolve("CURRENT"));
        var generation = create ? UUID.randomUUID() : RocksDbStore.initialGeneration(path, profile.id());
        var store = new RocksDbStore(path, profile.id() + generation, create);
        try {
            jdbc.update("INSERT INTO fingerprint_generation(singleton,generation) VALUES (1,?)", generation);
            return store;
        } catch (RuntimeException failure) {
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
    RocksDbFingerprintRepository fingerprintRepository(
            JdbcTemplate jdbc,
            RocksFingerprintIndex index,
            FingerprintProfileIdProvider profile,
            FingerprintProjection projection,
            PipelineTelemetry telemetry) {
        return new RocksDbFingerprintRepository(jdbc, index, projection, profile.id(), telemetry);
    }
}
