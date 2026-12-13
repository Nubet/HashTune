package com.norbertfila.hashtune.repository.fingerprint;

import com.norbertfila.hashtune.entity.fingerprint.FingerprintOccurrence;
import com.norbertfila.hashtune.repository.fingerprint.FingerprintRepository.FingerprintMatch;
import com.norbertfila.hashtune.repository.fingerprint.PostingCodec.Posting;
import java.nio.ByteBuffer;
import java.util.ArrayList;
import java.util.Collection;
import java.util.Comparator;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.TreeSet;
import java.util.UUID;
import org.rocksdb.ReadOptions;
import org.rocksdb.RocksDBException;
import org.rocksdb.WriteBatch;

final class RocksFingerprintIndex {
    private static final int BATCH_SIZE = 1024;
    private final RocksDbStore store;

    RocksFingerprintIndex(RocksDbStore store) {
        this.store = store;
    }

    static byte[] key(int id) {
        return ByteBuffer.allocate(4).putInt(id).array();
    }

    static byte[] key(UUID id) {
        return ByteBuffer.allocate(16)
                .putLong(id.getMostSignificantBits())
                .putLong(id.getLeastSignificantBits())
                .array();
    }

    List<FingerprintMatch> findMatches(Collection<Long> hashes) {
        var unique = hashes.stream().distinct().map(Math::toIntExact).toList();
        return store.read(snapshot -> {
            var results = new ArrayList<FingerprintMatch>();
            var ids = new HashMap<Integer, UUID>();
            for (int start = 0; start < unique.size(); start += BATCH_SIZE) {
                var chunk = unique.subList(start, Math.min(start + BATCH_SIZE, unique.size()));
                var lists = load(snapshot, chunk);
                var missing = lists.stream()
                        .flatMap(List::stream)
                        .map(Posting::track)
                        .filter(id -> !ids.containsKey(id))
                        .distinct()
                        .toList();
                var values = store.getAll(
                        snapshot,
                        store.metadata,
                        missing.stream().map(RocksFingerprintIndex::key).toList());
                for (int i = 0; i < missing.size(); i++) {
                    if (values.get(i) == null) throw new IllegalStateException("Missing track mapping");
                    var bytes = ByteBuffer.wrap(values.get(i));
                    ids.put(missing.get(i), new UUID(bytes.getLong(), bytes.getLong()));
                }
                for (int i = 0; i < chunk.size(); i++) {
                    for (var posting : lists.get(i))
                        results.add(new FingerprintMatch(chunk.get(i), ids.get(posting.track()), posting.offset()));
                }
            }
            return results;
        });
    }

    private List<List<Posting>> load(ReadOptions snapshot, List<Integer> hashes) throws RocksDBException {
        return store
                .getAll(
                        snapshot,
                        store.postings,
                        hashes.stream().map(RocksFingerprintIndex::key).toList())
                .stream()
                .map(PostingCodec::decode)
                .toList();
    }

    long revision(UUID id) {
        return store.read(snapshot -> {
            byte[] data = store.get(snapshot, store.tracks, key(id));
            return data == null ? -1L : ByteBuffer.wrap(data).getLong();
        });
    }

    long count(UUID id) {
        return store.read(snapshot -> {
            byte[] data = store.get(snapshot, store.tracks, key(id));
            return data == null ? 0L : (long) ByteBuffer.wrap(data).getInt(Long.BYTES);
        });
    }

    static byte[] reverse(long revision, int count, Collection<Integer> sortedHashes) {
        var bytes = ByteBuffer.allocate(12 + 4 * sortedHashes.size())
                .putLong(revision)
                .putInt(count);
        int previous = 0;
        for (int hash : sortedHashes) {
            bytes.putInt(hash - previous);
            previous = hash;
        }
        return bytes.array();
    }

    synchronized void apply(UUID uuid, int id, long revision, List<FingerprintOccurrence> entries) {
        var grouped = new HashMap<Integer, List<Posting>>();
        for (var entry : entries) {
            int hash = Math.toIntExact(entry.hash());
            grouped.computeIfAbsent(hash, ignored -> new ArrayList<>()).add(new Posting(id, entry.anchorOffsetMs()));
        }
        store.read(snapshot -> {
            var current = store.get(snapshot, store.tracks, key(uuid));
            var changed = new TreeSet<>(grouped.keySet());
            if (current != null) {
                var data = ByteBuffer.wrap(current);
                if (data.getLong() >= revision) return null;
                data.getInt();
                int hash = 0;
                while (data.hasRemaining()) {
                    hash = Math.addExact(hash, data.getInt());
                    changed.add(hash);
                }
            }
            try (var batch = new WriteBatch()) {
                var hashes = List.copyOf(changed);
                for (int start = 0; start < hashes.size(); start += BATCH_SIZE) {
                    replaceLists(
                            snapshot,
                            batch,
                            id,
                            grouped,
                            hashes.subList(start, Math.min(start + BATCH_SIZE, hashes.size())));
                }
                batch.put(store.metadata, key(id), key(uuid));
                batch.put(store.tracks, key(uuid), reverse(revision, entries.size(), new TreeSet<>(grouped.keySet())));
                store.commit(batch);
            }
            return null;
        });
    }

    private void replaceLists(
            ReadOptions snapshot, WriteBatch batch, int id, Map<Integer, List<Posting>> grouped, List<Integer> hashes)
            throws RocksDBException {
        var lists = load(snapshot, hashes);
        for (int i = 0; i < hashes.size(); i++) {
            int hash = hashes.get(i);
            var postings = lists.get(i);
            postings.removeIf(entry -> entry.track() == id);
            postings.addAll(grouped.getOrDefault(hash, List.of()));
            postings.sort(Comparator.comparingInt(Posting::track).thenComparingInt(Posting::offset));
            if (postings.isEmpty()) batch.delete(store.postings, key(hash));
            else batch.put(store.postings, key(hash), PostingCodec.encode(postings));
        }
    }
}
