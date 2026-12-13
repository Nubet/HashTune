package com.norbertfila.hashtune.repository.fingerprint;

import static com.norbertfila.hashtune.repository.fingerprint.RocksFingerprintIndex.key;
import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;

import com.norbertfila.hashtune.entity.fingerprint.FingerprintOccurrence;
import com.norbertfila.hashtune.repository.fingerprint.PostingCodec.Posting;
import java.io.IOException;
import java.io.PrintWriter;
import java.nio.ByteBuffer;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Comparator;
import java.util.List;
import java.util.Locale;
import java.util.TreeMap;
import java.util.TreeSet;
import java.util.UUID;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable;
import org.junit.jupiter.api.io.TempDir;
import org.rocksdb.Statistics;
import org.rocksdb.TickerType;
import org.rocksdb.WriteBatch;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.core.RowCallbackHandler;
import org.springframework.jdbc.datasource.DriverManagerDataSource;

@EnabledIfEnvironmentVariable(named = "PILOT_URL", matches = "jdbc:postgresql://127[.]0[.]0[.]1:.*")
class ContinuousIndexBenchmarkTest {
    record Track(UUID uuid, int id, List<FingerprintOccurrence> entries) {}

    @TempDir
    Path temp;

    private final Path root = Path.of(System.getenv("PILOT_DIR"));
    private final JdbcTemplate jdbc = new JdbcTemplate(new DriverManagerDataSource(System.getenv("PILOT_URL")));
    private String profile;

    @Test
    void compare() throws Exception {
        profile = jdbc.queryForObject("SELECT DISTINCT profile_id FROM fingerprint_index_metadata", String.class);
        var tracks = sample();
        var seed = copy(root.resolve("base"), "seed");
        try (var store = new RocksDbStore(seed, profile, false)) {
            var index = new RocksFingerprintIndex(store);
            for (var t : tracks) {
                assertEquals(t.entries.size(), index.count(t.uuid));
                assertArrayEquals(key(t.uuid), store.read(s -> store.get(s, store.metadata, key(t.id))));
                index.apply(t.uuid, t.id, 1, List.of());
            }
            store.finishBuild();
        }
        copy(root.resolve("base"), "reindex");
        try (var out = new PrintWriter(Files.newBufferedWriter(root.resolve("continuous.csv")));
                var reference = new RocksDbStore(root.resolve("base"), profile, false)) {
            out.println("mode,phase,ms,lists,logical,wal,flush,compact,bytes,peak");
            for (int width : List.of(1, 5, 10, 20)) {
                var path = copy(seed, "batch" + width);
                try (var stats = new Statistics();
                        var store = new RocksDbStore(path, profile, false, stats)) {
                    var index = new RocksFingerprintIndex(store);
                    String mode = "add" + width;
                    report(out, mode, "start", 0, 0, stats, path, 0);
                    long peak = 0, lists = 0, nanos = 0;
                    for (int i = 0; i < tracks.size(); i += width) {
                        var group = tracks.subList(i, i + width);
                        long start = System.nanoTime();
                        if (width == 1) {
                            var t = group.getFirst();
                            index.apply(t.uuid, t.id, 2, t.entries);
                        } else insert(store, group);
                        nanos += System.nanoTime() - start;
                        peak = Math.max(peak, size(path));
                        lists += hashes(group).size();
                    }
                    report(out, mode, "auto", nanos, lists, stats, path, peak);
                    Thread.sleep(10000);
                    report(out, mode, "idle", nanos, lists, stats, path, peak);
                    store.finishBuild();
                    report(out, mode, "forced", nanos, lists, stats, path, peak);
                    verify(reference, store, tracks, 2);
                }
            }
            reindex(tracks, out);
        }
    }

    @Test
    void uninterruptedWrites() throws Exception {
        profile = jdbc.queryForObject("SELECT DISTINCT profile_id FROM fingerprint_index_metadata", String.class);
        var tracks = sample();
        var path = copy(root.resolve("base"), "stream");
        try (var out = new PrintWriter(Files.newBufferedWriter(root.resolve("stream.csv")));
                var storeReference = new RocksDbStore(root.resolve("base"), profile, false);
                var stats = new Statistics();
                var store = new RocksDbStore(path, profile, false, stats)) {
            out.println("mode,phase,ms,lists,logical,wal,flush,compact,bytes,peak");
            var index = new RocksFingerprintIndex(store);
            long start = System.nanoTime(), peak = 0;
            int operations = 0;
            for (int revision = 1; revision <= 3; revision++) {
                for (var track : tracks) {
                    index.apply(track.uuid, track.id, revision, revision == 2 ? List.of() : track.entries);
                    peak = Math.max(peak, size(path));
                    if (++operations % 25 == 0)
                        report(out, "stream", "op" + operations, System.nanoTime() - start, 0, stats, path, peak);
                }
            }
            Thread.sleep(10000);
            report(out, "stream", "idle", System.nanoTime() - start, 0, stats, path, peak);
            store.finishBuild();
            report(out, "stream", "forced", System.nanoTime() - start, 0, stats, path, peak);
            verify(storeReference, store, tracks, 3);
        }
    }

    private List<Track> sample() {
        var tracks =
                jdbc.query("""
                        SELECT track_id,row_number() OVER (ORDER BY track_id) FROM fingerprint_index_metadata
                        ORDER BY md5(track_id::text) LIMIT 100
                        """, (rs, i) -> new Track(rs.getObject(1, UUID.class), rs.getInt(2), new ArrayList<>()));
        assertEquals(100, tracks.size());
        for (var t : tracks)
            jdbc.query(
                    "SELECT hash,anchor_offset_ms FROM audio_fingerprints WHERE track_id=?",
                    (RowCallbackHandler) rs -> t.entries.add(new FingerprintOccurrence(rs.getLong(1), rs.getInt(2))),
                    t.uuid);
        return tracks;
    }

    private Path copy(Path source, String name) throws IOException {
        var target = Files.createDirectory(temp.resolve(name));
        try (var files = Files.list(source)) {
            for (var f : files.toList()) Files.copy(f, target.resolve(f.getFileName()));
        }
        return target;
    }

    private static long size(Path path) throws IOException {
        try (var files = Files.list(path)) {
            return files.mapToLong(p -> p.toFile().length()).sum();
        }
    }

    private static void report(
            PrintWriter out, String mode, String phase, long nanos, long lists, Statistics stats, Path path, long peak)
            throws IOException {
        out.printf(
                Locale.ROOT,
                "%s,%s,%.3f,%d,%d,%d,%d,%d,%d,%d%n",
                mode,
                phase,
                nanos / 1e6,
                lists,
                stats.getTickerCount(TickerType.BYTES_WRITTEN),
                stats.getTickerCount(TickerType.WAL_FILE_BYTES),
                stats.getTickerCount(TickerType.FLUSH_WRITE_BYTES),
                stats.getTickerCount(TickerType.COMPACT_WRITE_BYTES),
                size(path),
                peak);
        out.flush();
    }

    private static TreeSet<Integer> hashes(List<Track> tracks) {
        var keys = new TreeSet<Integer>();
        for (var t : tracks) for (var e : t.entries) keys.add(Math.toIntExact(e.hash()));
        return keys;
    }

    // Insert-only prototype. The fixture has already removed these IDs from every list.
    private static void insert(RocksDbStore store, List<Track> group) {
        store.read(snapshot -> {
            try (var batch = new WriteBatch()) {
                var additions = new TreeMap<Integer, List<Posting>>();
                for (var t : group) {
                    var reverse = new TreeSet<Integer>();
                    for (var e : t.entries) {
                        int h = Math.toIntExact(e.hash());
                        reverse.add(h);
                        additions.computeIfAbsent(h, k -> new ArrayList<>()).add(new Posting(t.id, e.anchorOffsetMs()));
                    }
                    batch.put(store.metadata, key(t.id), key(t.uuid));
                    batch.put(store.tracks, key(t.uuid), RocksFingerprintIndex.reverse(2, t.entries.size(), reverse));
                }
                var hashes = List.copyOf(additions.keySet());
                for (int i = 0; i < hashes.size(); i += 1024) {
                    var chunk = hashes.subList(i, Math.min(i + 1024, hashes.size()));
                    var keys = chunk.stream().map(RocksFingerprintIndex::key).toList();
                    var old = store.getAll(snapshot, store.postings, keys);
                    for (int j = 0; j < chunk.size(); j++) {
                        var list = PostingCodec.decode(old.get(j));
                        list.addAll(additions.get(chunk.get(j)));
                        list.sort(Comparator.comparingInt(Posting::track).thenComparingInt(Posting::offset));
                        batch.put(store.postings, keys.get(j), PostingCodec.encode(list));
                    }
                }
                store.commit(batch);
            }
            return null;
        });
    }

    private static void verify(RocksDbStore reference, RocksDbStore store, List<Track> tracks, long revision) {
        var keys = hashes(tracks).stream().map(RocksFingerprintIndex::key).toList();
        var index = new RocksFingerprintIndex(store);
        for (var t : tracks) {
            assertEquals(t.entries.size(), index.count(t.uuid));
            assertEquals(revision, index.revision(t.uuid));
            assertArrayEquals(key(t.uuid), store.read(s -> store.get(s, store.metadata, key(t.id))));
            assertArrayEquals(
                    RocksFingerprintIndex.reverse(revision, t.entries.size(), hashes(List.of(t))),
                    store.read(s -> store.get(s, store.tracks, key(t.uuid))));
        }
        for (int i = 0; i < keys.size(); i += 1024) {
            var chunk = keys.subList(i, Math.min(i + 1024, keys.size()));
            var expected = reference.read(s -> reference.getAll(s, reference.postings, chunk));
            var actual = store.read(s -> store.getAll(s, store.postings, chunk));
            for (int j = 0; j < chunk.size(); j++) assertArrayEquals(expected.get(j), actual.get(j));
        }
    }

    private static byte[] digest(List<FingerprintOccurrence> entries) {
        var data = new long[entries.size()];
        for (int i = 0; i < data.length; i++) {
            var e = entries.get(i);
            data[i] = ((long) Math.toIntExact(e.hash()) << 32) | Integer.toUnsignedLong(e.anchorOffsetMs());
        }
        Arrays.sort(data);
        var bytes = ByteBuffer.allocate(data.length * 8);
        bytes.asLongBuffer().put(data);
        try {
            return MessageDigest.getInstance("SHA-256").digest(bytes.array());
        } catch (NoSuchAlgorithmException e) {
            throw new IllegalStateException(e);
        }
    }

    private void reindex(List<Track> tracks, PrintWriter out) throws Exception {
        var path = temp.resolve("reindex");
        var cached = tracks.stream().map(t -> digest(t.entries)).toList();
        var first = tracks.getFirst().entries;
        assertArrayEquals(cached.getFirst(), digest(first.reversed()));
        assertFalse(Arrays.equals(cached.getFirst(), digest(first.subList(1, first.size()))));
        try (var stats = new Statistics();
                var store = new RocksDbStore(path, profile, false, stats)) {
            var index = new RocksFingerprintIndex(store);
            for (boolean skip : List.of(true, false)) {
                long start = System.nanoTime();
                for (int i = 0; i < tracks.size(); i++) {
                    var t = tracks.get(i);
                    if (skip && Arrays.equals(cached.get(i), digest(t.entries))) continue;
                    index.apply(t.uuid, t.id, 1, t.entries);
                }
                long elapsed = System.nanoTime() - start;
                report(out, skip ? "skip" : "rewrite", "end", elapsed, 0, stats, path, 0);
                for (var t : tracks) assertEquals(skip ? 0 : 1, index.revision(t.uuid));
            }
        }
    }
}
