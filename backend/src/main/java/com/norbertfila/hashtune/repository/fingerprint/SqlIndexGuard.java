package com.norbertfila.hashtune.repository.fingerprint;

import jakarta.annotation.PostConstruct;
import lombok.RequiredArgsConstructor;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.boot.sql.init.dependency.DependsOnDatabaseInitialization;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Component;

@Component
@DependsOnDatabaseInitialization
@ConditionalOnProperty(name = "app.fingerprints.mode", havingValue = "postgres", matchIfMissing = true)
@RequiredArgsConstructor
class SqlIndexGuard {
    private final JdbcTemplate jdbc;

    @PostConstruct
    void checkRollback() {
        // The H2 test profile creates the entity schema without Flyway.
        if (!Boolean.TRUE.equals(jdbc.queryForObject("""
            SELECT EXISTS (SELECT 1 FROM information_schema.tables
                WHERE lower(table_name)='fingerprint_generation' AND table_schema=current_schema)
            """, Boolean.class))) return;
        if (Boolean.TRUE.equals(jdbc.queryForObject(
                "SELECT EXISTS(SELECT 1 FROM fingerprint_generation WHERE rocks_only)", Boolean.class)))
            throw new IllegalStateException("Rebuild SQL fingerprints before rolling back RocksDB-only writes");
        // Once SQL accepts unmirrored writes the old generation cannot be reopened safely.
        jdbc.update("DELETE FROM fingerprint_generation WHERE NOT rocks_only");
    }
}
