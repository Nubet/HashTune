package com.norbertfila.hashtune.repository.fingerprint;

import static org.assertj.core.api.Assertions.assertThat;

import com.norbertfila.hashtune.entity.fingerprint.FingerprintOccurrence;
import com.norbertfila.hashtune.repository.fingerprint.FingerprintRepository.FingerprintMatch;
import java.util.List;
import java.util.UUID;
import org.junit.jupiter.api.Test;

abstract class FingerprintRepositoryContract {
    abstract FingerprintRepository repository();

    final UUID first = UUID.randomUUID();
    final UUID second = UUID.randomUUID();

    @Test
    void preservesDuplicatesAndOtherTracksAcrossReplacementAndDeletion() {
        var index = repository();

        var shared = new FingerprintOccurrence(7, 23);
        index.replace(first, List.of(shared, shared, new FingerprintOccurrence(8, 123)));
        index.replace(second, List.of(shared));
        assertThat(index.countByTrackId(first)).isEqualTo(3);
        assertThat(index.findMatches(List.of())).isEmpty();
        var hit = new FingerprintMatch(7, first, 23);
        var other = new FingerprintMatch(7, second, 23);
        assertThat(index.findMatches(List.of(7L, 7L, 99L))).containsExactlyInAnyOrder(hit, hit, other);
        index.replace(first, List.of(new FingerprintOccurrence(9, 0)));
        assertThat(index.findMatches(List.of(7L, 8L, 9L)))
                .containsExactlyInAnyOrder(other, new FingerprintMatch(9, first, 0));
        index.deleteByTrackId(first);
        index.deleteByTrackId(first);
        assertThat(index.countByTrackId(first)).isZero();
        assertThat(index.findMatches(List.of(7L, 9L))).containsExactly(other);
    }
}
