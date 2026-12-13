package com.norbertfila.hashtune.service.fingerprint;

import static org.assertj.core.api.Assertions.assertThat;

import com.norbertfila.hashtune.entity.fingerprint.FingerprintOccurrence;
import com.norbertfila.hashtune.repository.fingerprint.FingerprintRepository.FingerprintMatch;
import java.util.List;
import java.util.UUID;
import org.junit.jupiter.api.Test;

class FingerprintMatcherTest {
    private final FingerprintMatcher matcher = new FingerprintMatcher();

    @Test
    void explainsRejectedCandidatesWithoutReturningThemAsMatches() {
        UUID track = UUID.randomUUID();
        List<FingerprintOccurrence> one = List.of(new FingerprintOccurrence(10, 0));
        assertThat(matcher.diagnose(List.of(), List.of()).reason()).isEqualTo("empty_fingerprints");
        assertThat(matcher.diagnose(one, List.of()).reason()).isEqualTo("no_hash_matches");
        var cluster = matcher.diagnose(one, List.of(new FingerprintMatch(10, track, 1000)));
        assertThat(cluster.reason()).isEqualTo("cluster_too_small");
        assertThat(cluster.match().trackId()).isNull();
        assertThat(cluster.bestCandidate().offsetClusterSize()).isEqualTo(1);

        var many = java.util.stream.IntStream.range(0, 1000)
                .mapToObj(i -> new FingerprintOccurrence(i, i * 100))
                .toList();
        var eight = java.util.stream.IntStream.range(0, 8)
                .mapToObj(i -> new FingerprintMatch(i, track, i * 100 + 1000))
                .toList();
        assertThat(matcher.diagnose(many, eight).reason()).isEqualTo("confidence_too_low");

        var collisions = java.util.stream.IntStream.range(0, 6800)
                .mapToObj(i -> new FingerprintMatch(10, track, (i / 8) * 50))
                .toList();
        assertThat(matcher.diagnose(one, collisions).reason()).isEqualTo("significance_too_low");
    }

    @Test
    void selectsTrackWithTheStrongestTimeAlignedCluster() {
        UUID matchingTrack = UUID.randomUUID();
        UUID unrelatedTrack = UUID.randomUUID();
        List<FingerprintOccurrence> sample = List.of(
                new FingerprintOccurrence(10, 1_000),
                new FingerprintOccurrence(20, 2_000),
                new FingerprintOccurrence(30, 3_000),
                new FingerprintOccurrence(40, 4_000),
                new FingerprintOccurrence(50, 5_000),
                new FingerprintOccurrence(60, 6_000),
                new FingerprintOccurrence(70, 7_000),
                new FingerprintOccurrence(80, 8_000));
        List<FingerprintMatch> stored = List.of(
                new FingerprintMatch(10, matchingTrack, 11_000),
                new FingerprintMatch(20, matchingTrack, 12_000),
                new FingerprintMatch(30, matchingTrack, 13_000),
                new FingerprintMatch(40, matchingTrack, 14_000),
                new FingerprintMatch(50, matchingTrack, 15_000),
                new FingerprintMatch(60, matchingTrack, 16_000),
                new FingerprintMatch(70, matchingTrack, 17_000),
                new FingerprintMatch(80, matchingTrack, 18_000),
                new FingerprintMatch(10, unrelatedTrack, 5_000),
                new FingerprintMatch(20, unrelatedTrack, 9_000));

        FingerprintMatcher.MatchResult result = matcher.match(sample, stored);

        assertThat(result.trackId()).isEqualTo(matchingTrack);
        assertThat(result.matchedAtMs()).isEqualTo(10_000);
        assertThat(result.hashMatches()).isEqualTo(8);
        assertThat(result.offsetClusterSize()).isEqualTo(8);
    }

    @Test
    void returnsNoMatchWhenThereIsNoReliableOffsetCluster() {
        UUID trackId = UUID.randomUUID();
        List<FingerprintOccurrence> sample = List.of(new FingerprintOccurrence(10, 1_000));
        List<FingerprintMatch> stored = List.of(new FingerprintMatch(10, trackId, 11_000));

        FingerprintMatcher.MatchResult result = matcher.match(sample, stored);

        assertThat(result.trackId()).isNull();
    }
}
