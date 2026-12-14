package com.norbertfila.hashtune.service.fingerprint;

import static org.assertj.core.api.Assertions.assertThat;

import com.norbertfila.hashtune.entity.fingerprint.FingerprintOccurrence;
import com.norbertfila.hashtune.repository.fingerprint.FingerprintRepository.FingerprintMatch;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;
import java.util.UUID;
import java.util.function.Function;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.core.RowCallbackHandler;

public final class RecognitionReplay {
    private RecognitionReplay() {}

    public static void compare(JdbcTemplate jdbc, Function<List<Long>, List<FingerprintMatch>> lookup) {
        Map<UUID, List<FingerprintOccurrence>> samples = new TreeMap<>();
        jdbc.query("""
            SELECT track_id,hash,anchor_offset_ms FROM audio_fingerprints
            WHERE anchor_offset_ms>=10000 AND anchor_offset_ms<15000
            AND track_id IN (SELECT track_id FROM fingerprint_index_metadata ORDER BY track_id LIMIT 60)
            """, (RowCallbackHandler)
                row -> samples.computeIfAbsent(row.getObject(1, UUID.class), ignored -> new ArrayList<>())
                        .add(new FingerprintOccurrence(row.getLong(2), row.getInt(3) - 10000)));
        assertThat(samples).isNotEmpty();
        var matcher = new FingerprintMatcher();
        var sqlTimes = new ArrayList<Long>();
        var rocksTimes = new ArrayList<Long>();
        int correct = 0;
        for (var sample : samples.entrySet()) {
            var entries = sample.getValue();
            var hashes =
                    entries.stream().map(FingerprintOccurrence::hash).distinct().toList();
            long start = System.nanoTime();
            List<FingerprintMatch> hits = jdbc.query(
                    connection -> {
                        var statement = connection.prepareStatement(
                                "SELECT hash,track_id,anchor_offset_ms FROM audio_fingerprints WHERE hash=ANY(?)");
                        statement.setArray(1, connection.createArrayOf("bigint", hashes.toArray()));
                        return statement;
                    },
                    (row, n) -> new FingerprintMatch(row.getLong(1), row.getObject(2, UUID.class), row.getInt(3)));
            var expected = matcher.match(entries, hits);
            sqlTimes.add(System.nanoTime() - start);
            start = System.nanoTime();
            var actual = matcher.match(entries, lookup.apply(hashes));
            rocksTimes.add(System.nanoTime() - start);
            assertThat(actual).isEqualTo(expected);
            if (sample.getKey().equals(actual.trackId())) correct++;
        }
        System.out.printf(
                "Replay matches %d/%d, SQL p95 %.2f ms, RocksDB p95 %.2f ms%n",
                correct, samples.size(), p95(sqlTimes), p95(rocksTimes));
    }

    private static double p95(List<Long> timings) {
        timings.sort(Long::compare);
        return timings.get((int) Math.ceil(timings.size() * 0.95) - 1) / 1e6;
    }
}
