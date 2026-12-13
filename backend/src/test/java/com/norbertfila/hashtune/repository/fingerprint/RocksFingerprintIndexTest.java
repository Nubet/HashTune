package com.norbertfila.hashtune.repository.fingerprint;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.norbertfila.hashtune.entity.fingerprint.FingerprintOccurrence;
import java.nio.file.Path;
import java.util.List;
import java.util.UUID;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

class RocksFingerprintIndexTest {
    @TempDir
    Path path;

    @Test
    void reopensAndIgnoresStaleUpdates() {
        var id = UUID.randomUUID();
        var entries = List.of(new FingerprintOccurrence(7, 23), new FingerprintOccurrence(7, 23));
        try (var store = new RocksDbStore(path, "test", true)) {
            var index = new RocksFingerprintIndex(store);
            index.apply(id, 1, 1, entries);
            index.apply(id, 1, 2, List.of());
            index.apply(id, 1, 1, entries);
            assertThat(index.findMatches(List.of(7L))).isEmpty();
            index.apply(id, 1, 3, entries);
        }
        try (var store = new RocksDbStore(path, "test", false)) {
            var index = new RocksFingerprintIndex(store);
            assertThat(index.count(id)).isEqualTo(2);
            assertThat(index.findMatches(List.of(7L, 7L))).hasSize(2);
        }
        assertThatThrownBy(() -> new RocksDbStore(path, "wrong", false)).isInstanceOf(IllegalStateException.class);
    }
}
