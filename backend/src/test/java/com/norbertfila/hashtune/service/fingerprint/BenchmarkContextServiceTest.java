package com.norbertfila.hashtune.service.fingerprint;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

import com.norbertfila.hashtune.configuration.AudioProperties;
import java.util.UUID;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.boot.info.BuildProperties;
import org.springframework.core.env.StandardEnvironment;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DriverManagerDataSource;

class BenchmarkContextServiceTest {
    @Test
    void distinguishesUnknownAndChangedIndexesFromTheSourceCatalog() {
        JdbcTemplate jdbc = new JdbcTemplate(new DriverManagerDataSource(
                "jdbc:h2:mem:" + UUID.randomUUID() + ";MODE=PostgreSQL;DB_CLOSE_DELAY=-1", "sa", ""));
        jdbc.execute("CREATE TABLE tracks (id UUID PRIMARY KEY, checksum VARCHAR(64), status VARCHAR(32))");
        jdbc.execute("CREATE TABLE indexing_jobs (status VARCHAR(32))");
        jdbc.execute("CREATE TABLE audio_fingerprints (track_id UUID)");
        jdbc.execute(
                "CREATE TABLE fingerprint_index_metadata (track_id UUID, profile_id VARCHAR(64), fingerprint_count BIGINT, indexed_at TIMESTAMP WITH TIME ZONE)");
        UUID track = UUID.randomUUID();
        jdbc.update("INSERT INTO tracks VALUES (?, 'checksum', 'INDEXED')", track);
        AudioProperties audio = new AudioProperties();
        audio.setEngine("spectral");
        FingerprintProfile profile = new FingerprintProfile(audio);
        @SuppressWarnings("unchecked")
        ObjectProvider<BuildProperties> build = mock(ObjectProvider.class);
        java.util.Properties properties = new java.util.Properties();
        properties.put("revision", "test-build");
        when(build.getIfAvailable()).thenReturn(new BuildProperties(properties));
        BenchmarkContextService service =
                new BenchmarkContextService(jdbc, profile, audio, build, new StandardEnvironment());

        var legacy = service.snapshot();
        assertThat(legacy.indexProfiles()).containsEntry("unknown", 1L);
        jdbc.update(
                "INSERT INTO fingerprint_index_metadata VALUES (?, ?, 120, CURRENT_TIMESTAMP)", track, profile.id());
        var indexed = service.snapshot();
        assertThat(indexed.indexProfiles()).containsOnlyKeys(profile.id());
        assertThat(indexed.catalogId()).isEqualTo(legacy.catalogId());
        assertThat(indexed.indexId()).isNotEqualTo(legacy.indexId());
        assertThat(indexed.fingerprintRows()).isEqualTo(120);
        audio.getFingerprint().setFanOut(5);
        assertThat(new FingerprintProfile(audio).id()).isNotEqualTo(profile.id());
        jdbc.update("UPDATE tracks SET status = 'FAILED' WHERE id = ?", track);
        assertThat(service.snapshot().indexProfiles()).containsOnlyKeys("unready");
    }
}
