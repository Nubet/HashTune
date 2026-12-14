package com.norbertfila.hashtune.repository.fingerprint;

import com.norbertfila.hashtune.entity.fingerprint.FingerprintOccurrence;
import com.norbertfila.hashtune.service.fingerprint.FingerprintProfile;
import com.norbertfila.hashtune.telemetry.PipelineTelemetry;
import java.util.Collection;
import java.util.List;
import java.util.UUID;
import lombok.RequiredArgsConstructor;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.transaction.annotation.Transactional;

@RequiredArgsConstructor
public class RocksDbFingerprintRepository implements FingerprintRepository {
    private final JdbcTemplate jdbc;
    private final RocksFingerprintIndex index;
    private final FingerprintProjection projection;
    private final FingerprintProfile profile;
    private final PipelineTelemetry telemetry;

    @Override
    @Transactional
    public void replace(UUID trackId, List<FingerprintOccurrence> fingerprints) {
        lockTrack(trackId);
        projection.enqueue(trackId, fingerprints);
        jdbc.update("DELETE FROM fingerprint_index_metadata WHERE track_id=?", trackId);
        jdbc.update("""
            INSERT INTO fingerprint_index_metadata(track_id,profile_id,fingerprint_count,indexed_at)
            VALUES (?,?,?,CURRENT_TIMESTAMP)
            """, trackId, profile.id(), fingerprints.size());
        telemetry.afterCommit(() -> telemetry.amount("hashtune.fingerprint.persisted", "index", fingerprints.size()));
    }

    private void lockTrack(UUID trackId) {
        jdbc.queryForObject("SELECT id FROM tracks WHERE id=? FOR UPDATE", UUID.class, trackId);
    }

    @Override
    public long countByTrackId(UUID trackId) {
        projection.requireAvailable();
        return index.count(trackId);
    }

    @Override
    public List<FingerprintMatch> findMatches(Collection<Long> hashes) {
        projection.requireAvailable();
        return index.findMatches(hashes);
    }

    @Override
    @Transactional
    public void deleteByTrackId(UUID trackId) {
        lockTrack(trackId);
        projection.enqueue(trackId, List.of());
        jdbc.update("DELETE FROM fingerprint_index_metadata WHERE track_id=?", trackId);
    }
}
