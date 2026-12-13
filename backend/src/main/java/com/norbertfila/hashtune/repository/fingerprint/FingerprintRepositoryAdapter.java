package com.norbertfila.hashtune.repository.fingerprint;

import com.norbertfila.hashtune.entity.fingerprint.FingerprintOccurrence;
import com.norbertfila.hashtune.service.fingerprint.FingerprintProfile;
import com.norbertfila.hashtune.telemetry.PipelineStage;
import com.norbertfila.hashtune.telemetry.PipelineTelemetry;
import java.util.ArrayList;
import java.util.Collection;
import java.util.List;
import java.util.UUID;
import lombok.RequiredArgsConstructor;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Component;
import org.springframework.transaction.annotation.Transactional;

@Component
@RequiredArgsConstructor
public class FingerprintRepositoryAdapter implements FingerprintRepository {
    private static final int MAX_HASHES_PER_QUERY = 10_000;
    private static final int INSERT_BATCH_SIZE = 1_000;

    private final SpringDataFingerprintRepository repository;
    private final JdbcTemplate jdbcTemplate;
    private final PipelineTelemetry telemetry;
    private final FingerprintProfile profile;

    @Override
    @Transactional
    public void replace(UUID trackId, List<FingerprintOccurrence> fingerprints) {
        telemetry.measure("index", PipelineStage.FINGERPRINT_DELETE, () -> {
            repository.deleteByTrackId(trackId);
            return null;
        });
        telemetry.measure(
                "index",
                PipelineStage.FINGERPRINT_INSERT,
                () -> jdbcTemplate.batchUpdate(
                        "INSERT INTO audio_fingerprints (hash, track_id, anchor_offset_ms) VALUES (?, ?, ?)",
                        fingerprints,
                        INSERT_BATCH_SIZE,
                        (statement, fingerprint) -> {
                            statement.setLong(1, fingerprint.hash());
                            statement.setObject(2, trackId);
                            statement.setInt(3, fingerprint.anchorOffsetMs());
                        }));
        jdbcTemplate.update("DELETE FROM fingerprint_index_metadata WHERE track_id = ?", trackId);
        jdbcTemplate.update(
                "INSERT INTO fingerprint_index_metadata (track_id, profile_id, fingerprint_count, indexed_at) VALUES (?, ?, ?, ?)",
                trackId,
                profile.id(),
                fingerprints.size(),
                java.sql.Timestamp.from(java.time.Instant.now()));
        telemetry.afterCommit(() -> {
            telemetry.amount("hashtune.fingerprint.persisted", "index", fingerprints.size());
            telemetry.amount(
                    "hashtune.fingerprint.batches",
                    "index",
                    (fingerprints.size() + INSERT_BATCH_SIZE - 1) / INSERT_BATCH_SIZE);
        });
    }

    @Override
    @Transactional(readOnly = true)
    public long countByTrackId(UUID trackId) {
        return repository.countByTrackId(trackId);
    }

    @Override
    @Transactional(readOnly = true)
    public List<FingerprintMatch> findMatches(Collection<Long> hashes) {
        if (hashes.isEmpty()) {
            return List.of();
        }
        List<Long> distinctHashes = hashes.stream().distinct().toList();
        List<FingerprintMatch> matches = new ArrayList<>();
        for (int offset = 0; offset < distinctHashes.size(); offset += MAX_HASHES_PER_QUERY) {
            int end = Math.min(offset + MAX_HASHES_PER_QUERY, distinctHashes.size());
            repository.findByHashIn(distinctHashes.subList(offset, end)).stream()
                    .map(fingerprint -> new FingerprintMatch(
                            fingerprint.getHash(), fingerprint.getTrackId(), fingerprint.getAnchorOffsetMs()))
                    .forEach(matches::add);
        }
        return matches;
    }

    @Override
    @Transactional
    public void deleteByTrackId(UUID trackId) {
        repository.deleteByTrackId(trackId);
        jdbcTemplate.update("DELETE FROM fingerprint_index_metadata WHERE track_id = ?", trackId);
    }
}
