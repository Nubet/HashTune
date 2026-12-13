package com.norbertfila.hashtune.service.fingerprint;

import com.norbertfila.hashtune.entity.fingerprint.FingerprintOccurrence;
import com.norbertfila.hashtune.repository.fingerprint.FingerprintRepository.FingerprintMatch;
import java.util.Comparator;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.stream.Collectors;

final class FingerprintMatcher {
    static final int OFFSET_BUCKET_SIZE_MS = 50;
    static final int MINIMUM_OFFSET_CLUSTER_SIZE = 8;
    static final double MINIMUM_CONFIDENCE = 0.02;
    static final double OFFSET_BIN_COUNT = 850;
    static final double MINIMUM_SIGNIFICANCE = 3;

    MatchResult match(List<FingerprintOccurrence> sampleFingerprints, List<FingerprintMatch> storedMatches) {
        return diagnose(sampleFingerprints, storedMatches).match();
    }

    Decision diagnose(List<FingerprintOccurrence> sampleFingerprints, List<FingerprintMatch> storedMatches) {
        if (sampleFingerprints.isEmpty())
            return new Decision(MatchResult.noMatch(), MatchResult.noMatch(), "empty_fingerprints", List.of());
        if (storedMatches.isEmpty())
            return new Decision(MatchResult.noMatch(), MatchResult.noMatch(), "no_hash_matches", List.of());
        Map<Long, List<Integer>> sampleOffsetsByHash = sampleFingerprints.stream()
                .collect(Collectors.groupingBy(
                        FingerprintOccurrence::hash,
                        HashMap::new,
                        Collectors.mapping(FingerprintOccurrence::anchorOffsetMs, Collectors.toList())));

        Map<UUID, Map<Long, Integer>> offsetCountsByTrack = new HashMap<>();
        Map<UUID, Integer> totalMatchesByTrack = new HashMap<>();
        for (FingerprintMatch storedMatch : storedMatches) {
            List<Integer> sampleOffsets = sampleOffsetsByHash.get(storedMatch.hash());
            if (sampleOffsets == null) {
                continue;
            }
            for (int sampleOffset : sampleOffsets) {
                long offset = storedMatch.anchorOffsetMs() - (long) sampleOffset;
                long bucket = Math.floorDiv(offset, OFFSET_BUCKET_SIZE_MS);
                offsetCountsByTrack
                        .computeIfAbsent(storedMatch.trackId(), ignored -> new HashMap<>())
                        .merge(bucket, 1, Integer::sum);
                totalMatchesByTrack.merge(storedMatch.trackId(), 1, Integer::sum);
            }
        }

        List<MatchResult> candidates = offsetCountsByTrack.entrySet().stream()
                .map(entry -> bestTrackMatch(
                        entry.getKey(),
                        entry.getValue(),
                        totalMatchesByTrack.get(entry.getKey()),
                        sampleFingerprints.size()))
                .toList();
        MatchResult accepted = candidates.stream()
                .filter(result -> result.offsetClusterSize() >= MINIMUM_OFFSET_CLUSTER_SIZE)
                .filter(result -> result.confidence() >= MINIMUM_CONFIDENCE)
                .filter(result -> result.significance() >= MINIMUM_SIGNIFICANCE)
                .max(Comparator.comparingDouble(MatchResult::significance))
                .orElse(MatchResult.noMatch());
        MatchResult best = candidates.stream()
                .max(Comparator.comparingDouble(MatchResult::significance))
                .orElse(MatchResult.noMatch());
        String reason = accepted.trackId() != null
                ? "matched"
                : best.trackId() == null
                        ? "no_hash_matches"
                        : best.offsetClusterSize() < MINIMUM_OFFSET_CLUSTER_SIZE
                                ? "cluster_too_small"
                                : best.confidence() < MINIMUM_CONFIDENCE
                                        ? "confidence_too_low"
                                        : "significance_too_low";
        return new Decision(accepted, accepted.trackId() == null ? best : accepted, reason, candidates);
    }

    record Decision(MatchResult match, MatchResult bestCandidate, String reason, List<MatchResult> candidates) {
        int candidateCount() {
            return candidates.size();
        }

        List<MatchResult> topCandidates() {
            return candidates.stream()
                    .sorted(Comparator.comparingDouble(MatchResult::significance)
                            .reversed())
                    .limit(3)
                    .toList();
        }
    }

    private MatchResult bestTrackMatch(
            UUID trackId, Map<Long, Integer> offsetCounts, int totalMatches, int sampleFingerprintCount) {
        Map.Entry<Long, Integer> bestBucket = offsetCounts.entrySet().stream()
                .max(Map.Entry.comparingByValue())
                .orElseThrow();
        int clusterSize = bestBucket.getValue();
        double expectedMatches = totalMatches / OFFSET_BIN_COUNT;
        double significance = (clusterSize - expectedMatches) / Math.max(1, Math.sqrt(expectedMatches));
        double confidence = Math.min(1, clusterSize / (double) Math.max(1, sampleFingerprintCount));
        return new MatchResult(
                trackId,
                bestBucket.getKey() * OFFSET_BUCKET_SIZE_MS,
                confidence,
                totalMatches,
                clusterSize,
                significance);
    }

    record MatchResult(
            UUID trackId,
            long matchedAtMs,
            double confidence,
            int hashMatches,
            int offsetClusterSize,
            double significance) {
        static MatchResult noMatch() {
            return new MatchResult(null, 0, 0, 0, 0, 0);
        }
    }
}
