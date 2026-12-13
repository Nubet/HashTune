package com.norbertfila.hashtune.repository.fingerprint;

import com.norbertfila.hashtune.entity.fingerprint.FingerprintOccurrence;
import java.nio.ByteBuffer;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.transaction.support.TransactionSynchronization;
import org.springframework.transaction.support.TransactionSynchronizationManager;

final class FingerprintProjection {
    private final JdbcTemplate jdbc;
    private final RocksFingerprintIndex index;

    FingerprintProjection(JdbcTemplate jdbc, RocksFingerprintIndex index) {
        this.jdbc = jdbc;
        this.index = index;
    }

    // Keep the exact replacement in SQL until RocksDB confirms it. Source audio may already be gone.
    void enqueue(UUID track, List<FingerprintOccurrence> entries) {
        var payload = ByteBuffer.allocate(Math.multiplyExact(entries.size(), 8));
        for (var entry : entries) {
            if (entry.hash() < 0 || entry.hash() >= 1L << 30 || entry.anchorOffsetMs() < 0)
                throw new IllegalArgumentException("Invalid fingerprint");
            payload.putInt(Math.toIntExact(entry.hash())).putInt(entry.anchorOffsetMs());
        }
        jdbc.update("""
                INSERT INTO fingerprint_projection(track_id)
                SELECT ? WHERE NOT EXISTS (SELECT 1 FROM fingerprint_projection WHERE track_id=?)
                """, track, track);
        jdbc.update(
                "UPDATE fingerprint_projection SET revision=revision+1, pending=? WHERE track_id=?",
                payload.array(),
                track);
        var change = load(track);
        TransactionSynchronizationManager.registerSynchronization(new TransactionSynchronization() {
            @Override
            public void afterCommit() {
                // No second SQL connection while the committing transaction still owns its connection.
                apply(track, change);
            }
        });
    }

    private record Change(int id, long revision, byte[] payload) {}

    private Change load(UUID track) {
        return jdbc.queryForObject(
                "SELECT index_id,revision,pending FROM fingerprint_projection WHERE track_id=?",
                (row, n) -> new Change(row.getInt(1), row.getLong(2), row.getBytes(3)),
                track);
    }

    private void apply(UUID track, Change change) {
        var data = ByteBuffer.wrap(change.payload);
        var entries = new ArrayList<FingerprintOccurrence>(data.remaining() / 8);
        while (data.hasRemaining()) entries.add(new FingerprintOccurrence(data.getInt(), data.getInt()));
        index.apply(track, change.id, change.revision, entries);
    }

    @Scheduled(fixedDelayString = "${app.fingerprints.retry-ms:5000}")
    public void recover() {
        var pending = jdbc.query(
                "SELECT track_id FROM fingerprint_projection WHERE pending IS NOT NULL",
                (row, n) -> row.getObject(1, UUID.class));
        for (var track : pending) {
            var change = load(track);
            if (change.payload == null) continue;
            apply(track, change);
            jdbc.update(
                    "UPDATE fingerprint_projection SET pending=NULL WHERE track_id=? AND revision=?",
                    track,
                    change.revision);
        }
    }
}
