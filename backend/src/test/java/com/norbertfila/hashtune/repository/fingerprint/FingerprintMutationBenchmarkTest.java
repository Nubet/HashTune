package com.norbertfila.hashtune.repository.fingerprint;

import static org.assertj.core.api.Assertions.assertThat;

import com.norbertfila.hashtune.entity.fingerprint.FingerprintOccurrence;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.Locale;
import java.util.UUID;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable;
import org.junit.jupiter.api.io.TempDir;
import org.rocksdb.Statistics;
import org.rocksdb.TickerType;
import org.springframework.core.io.ClassPathResource;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.core.RowCallbackHandler;
import org.springframework.jdbc.datasource.DataSourceTransactionManager;
import org.springframework.jdbc.datasource.DriverManagerDataSource;
import org.springframework.jdbc.datasource.init.ResourceDatabasePopulator;
import org.springframework.transaction.support.TransactionTemplate;

@EnabledIfEnvironmentVariable(named = "FINGERPRINT_MUTATION_URL", matches = "jdbc:postgresql:.*")
class FingerprintMutationBenchmarkTest {
    private record Track(UUID uuid, int id, List<FingerprintOccurrence> entries) {}

    private record Counters(long batch, long wal, long flush, long compact) {
        static Counters read(Statistics stats) {
            return new Counters(
                    stats.getTickerCount(TickerType.BYTES_WRITTEN),
                    stats.getTickerCount(TickerType.WAL_FILE_BYTES),
                    stats.getTickerCount(TickerType.FLUSH_WRITE_BYTES),
                    stats.getTickerCount(TickerType.COMPACT_WRITE_BYTES));
        }

        Counters since(Counters before) {
            return new Counters(batch - before.batch, wal - before.wal, flush - before.flush, compact - before.compact);
        }
    }

    private static long diskBytes(Path path) throws Exception {
        try (var files = Files.list(path)) {
            return files.filter(Files::isRegularFile)
                    .mapToLong(file -> file.toFile().length())
                    .sum();
        }
    }

    @Test
    void measuresSequentialMutations(@TempDir Path path) throws Exception {
        var source = new DriverManagerDataSource(System.getenv("FINGERPRINT_MUTATION_URL"));
        var jdbc = new JdbcTemplate(source);
        var tx = new TransactionTemplate(new DataSourceTransactionManager(source));
        String profile =
                jdbc.queryForObject("SELECT DISTINCT profile_id FROM fingerprint_index_metadata", String.class);
        long catalogCount = jdbc.queryForObject("SELECT count(*) FROM fingerprint_index_metadata", Long.class);
        assertThat(catalogCount).isGreaterThanOrEqualTo(300);
        try (var stats = new Statistics();
                var store = new RocksDbStore(path, profile, true, stats)) {
            List<Track> tracks = tx.execute(status -> {
                status.setRollbackOnly();
                new ResourceDatabasePopulator(
                                new ClassPathResource("db/migration/V22__create_fingerprint_projection.sql"))
                        .execute(source);
                jdbc.execute("SET LOCAL work_mem='128MB'");
                new FingerprintBackfill(jdbc, store).build(profile, UUID.randomUUID());
                // Spread 200 tracks across the catalog by UUID, independent of track length.
                var selected = jdbc.query(
                        """
                        WITH ranked AS (
                            SELECT track_id,index_id,row_number() OVER (ORDER BY track_id)-1 n,
                                count(*) OVER () total FROM fingerprint_projection)
                        SELECT track_id,index_id FROM ranked
                        WHERE floor(n*200.0/total) <> floor((n-1)*200.0/total)
                        ORDER BY track_id
                        """, (row, n) -> new Track(row.getObject(1, UUID.class), row.getInt(2), new ArrayList<>()));
                assertThat(selected).hasSize(200);
                for (Track track : selected) {
                    jdbc.query(
                            "SELECT hash,anchor_offset_ms FROM audio_fingerprints WHERE track_id=?",
                            (RowCallbackHandler)
                                    row -> track.entries.add(new FingerprintOccurrence(row.getLong(1), row.getInt(2))),
                            track.uuid);
                }
                return selected;
            });
            var index = new RocksFingerprintIndex(store);
            List<Track> heldOut = java.util.stream.IntStream.range(0, 100)
                    .mapToObj(i -> tracks.get(2 * i))
                    .toList();
            List<Track> retained = java.util.stream.IntStream.range(0, 100)
                    .mapToObj(i -> tracks.get(2 * i + 1))
                    .toList();
            System.out.printf(
                    "CATALOG tracks=%d held_out_fingerprints=%d reindex_fingerprints=%d%n",
                    catalogCount, entries(heldOut), entries(retained));
            for (Track track : heldOut) index.apply(track.uuid, track.id, 1, List.of());
            store.finishBuild();
            System.out.println("BASELINE bytes=" + diskBytes(path));
            run("add", heldOut, 2, false, index, store, stats, path);
            run("delete", heldOut, 3, true, index, store, stats, path);
            run("reindex", retained, 1, false, index, store, stats, path);
            for (Track track : heldOut) assertThat(index.count(track.uuid)).isZero();
            for (Track track : retained) assertThat(index.count(track.uuid)).isEqualTo(track.entries.size());
        }
        try (var store = new RocksDbStore(path, profile, false)) {
            System.out.println("REOPEN bytes=" + diskBytes(path));
        }
    }

    private static long entries(List<Track> tracks) {
        return tracks.stream().mapToLong(track -> track.entries.size()).sum();
    }

    private static void run(
            String name,
            List<Track> tracks,
            long revision,
            boolean delete,
            RocksFingerprintIndex index,
            RocksDbStore store,
            Statistics stats,
            Path path)
            throws Exception {
        var timings = new ArrayList<Long>();
        var changedTracks = tracks.stream().map(Track::uuid).collect(java.util.stream.Collectors.toSet());
        var sharedHashes = tracks.stream()
                .flatMap(track -> track.entries.stream()
                        .map(FingerprintOccurrence::hash)
                        .distinct()
                        .limit(32))
                .distinct()
                .toList();
        var sharedBefore = index.findMatches(sharedHashes).stream()
                .filter(hit -> !changedTracks.contains(hit.trackId()))
                .toList();
        Counters before = Counters.read(stats);
        long startBytes = diskBytes(path);
        long peakBytes = startBytes;
        long loopStart = System.nanoTime();
        for (int i = 0; i < tracks.size(); i++) {
            Track track = tracks.get(i);
            var expected = delete ? List.<FingerprintOccurrence>of() : track.entries;
            long start = System.nanoTime();
            index.apply(track.uuid, track.id, revision, expected);
            long nanos = System.nanoTime() - start;
            timings.add(nanos);
            long bytes = diskBytes(path);
            peakBytes = Math.max(peakBytes, bytes);
            System.out.printf(
                    Locale.ROOT, "OP %s,%d,%d,%.3f,%d%n", name, i + 1, track.entries.size(), nanos / 1e6, bytes);
        }
        long loopNanos = System.nanoTime() - loopStart;
        Counters changes = Counters.read(stats).since(before);
        long endBytes = diskBytes(path);
        long compactStart = System.nanoTime();
        Counters beforeCompaction = Counters.read(stats);
        store.finishBuild();
        long compactNanos = System.nanoTime() - compactStart;
        Counters compaction = Counters.read(stats).since(beforeCompaction);
        long compactBytes = diskBytes(path);
        long validationStart = System.nanoTime();
        for (Track track : tracks) verify(track, delete ? List.of() : track.entries, index);
        assertThat(index.findMatches(sharedHashes).stream()
                        .filter(hit -> !changedTracks.contains(hit.trackId()))
                        .toList())
                .containsExactlyInAnyOrderElementsOf(sharedBefore);
        long validationNanos = System.nanoTime() - validationStart;
        timings.sort(Long::compare);
        System.out.printf(
                Locale.ROOT,
                "PHASE %s total_ms=%.3f loop_ms=%.3f p50_ms=%.3f p95_ms=%.3f max_ms=%.3f start_bytes=%d end_bytes=%d sampled_peak_bytes=%d compact_bytes=%d compact_ms=%.3f batch_bytes=%d wal_bytes=%d flush_bytes=%d lsm_compact_bytes=%d manual_flush_bytes=%d manual_compact_bytes=%d validation_ms=%.3f%n",
                name,
                timings.stream().mapToLong(Long::longValue).sum() / 1e6,
                loopNanos / 1e6,
                timings.get(49) / 1e6,
                timings.get(94) / 1e6,
                timings.getLast() / 1e6,
                startBytes,
                endBytes,
                peakBytes,
                compactBytes,
                compactNanos / 1e6,
                changes.batch,
                changes.wal,
                changes.flush,
                changes.compact,
                compaction.flush,
                compaction.compact,
                validationNanos / 1e6);
    }

    private static void verify(Track track, List<FingerprintOccurrence> expected, RocksFingerprintIndex index) {
        var hashes = track.entries.stream()
                .map(FingerprintOccurrence::hash)
                .distinct()
                .toList();
        var actual = index.findMatches(hashes).stream()
                .filter(hit -> hit.trackId().equals(track.uuid))
                .map(hit -> new FingerprintOccurrence(hit.hash(), hit.anchorOffsetMs()))
                .toList();
        Comparator<FingerprintOccurrence> order = Comparator.comparingLong(FingerprintOccurrence::hash)
                .thenComparingInt(FingerprintOccurrence::anchorOffsetMs);
        assertThat(actual.stream().sorted(order).toList())
                .isEqualTo(expected.stream().sorted(order).toList());
        assertThat(index.count(track.uuid)).isEqualTo(expected.size());
    }
}
