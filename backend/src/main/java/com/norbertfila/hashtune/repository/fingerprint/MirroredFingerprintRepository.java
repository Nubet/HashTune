package com.norbertfila.hashtune.repository.fingerprint;

import com.norbertfila.hashtune.entity.fingerprint.FingerprintOccurrence;
import java.util.Collection;
import java.util.HashMap;
import java.util.List;
import java.util.UUID;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.transaction.annotation.Transactional;

@Slf4j
@RequiredArgsConstructor
class MirroredFingerprintRepository implements FingerprintRepository {
    private final FingerprintRepositoryAdapter sql;
    private final RocksDbFingerprintRepository rocks;
    private final FingerprintProjection projection;
    private final boolean shadow;

    @Override
    @Transactional
    public void replace(UUID trackId, List<FingerprintOccurrence> fingerprints) {
        rocks.lockTrack(trackId);
        sql.replace(trackId, fingerprints);
        projection.enqueue(trackId, fingerprints);
    }

    @Override
    @Transactional
    public void deleteByTrackId(UUID trackId) {
        rocks.lockTrack(trackId);
        sql.deleteByTrackId(trackId);
        projection.enqueue(trackId, List.of());
    }

    @Override
    public long countByTrackId(UUID trackId) {
        return shadow ? sql.countByTrackId(trackId) : rocks.countByTrackId(trackId);
    }

    @Override
    public List<FingerprintMatch> findMatches(Collection<Long> hashes) {
        if (!shadow) return rocks.findMatches(hashes);
        var expected = sql.findMatches(hashes);
        try {
            var actual = rocks.findMatches(hashes);
            if (!sameMatches(expected, actual))
                log.error(
                        "Fingerprint shadow mismatch for {} hashes, SQL rows {}, RocksDB rows {}",
                        hashes.size(),
                        expected.size(),
                        actual.size());
        } catch (RuntimeException failure) {
            log.error("Fingerprint shadow lookup failed", failure);
        }
        return expected;
    }

    static boolean sameMatches(List<FingerprintMatch> expected, List<FingerprintMatch> actual) {
        if (expected.size() != actual.size()) return false;
        var counts = new HashMap<FingerprintMatch, Integer>();
        for (var match : expected) counts.merge(match, 1, Integer::sum);
        for (var match : actual) if (counts.merge(match, -1, Integer::sum) < 0) return false;
        return true;
    }
}
