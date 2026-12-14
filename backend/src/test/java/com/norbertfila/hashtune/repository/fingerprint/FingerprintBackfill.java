package com.norbertfila.hashtune.repository.fingerprint;

import static com.norbertfila.hashtune.repository.fingerprint.RocksFingerprintIndex.key;

import com.norbertfila.hashtune.repository.fingerprint.PostingCodec.Posting;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.UUID;
import org.rocksdb.WriteBatch;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.core.RowCallbackHandler;
import org.springframework.transaction.support.TransactionSynchronizationManager;

final class FingerprintBackfill {
    private final JdbcTemplate jdbc;
    private final RocksDbStore store;

    FingerprintBackfill(JdbcTemplate jdbc, RocksDbStore store) {
        this.jdbc = jdbc;
        this.store = store;
    }

    // Run before serving traffic, with the old writer stopped. PostgreSQL cursors need a transaction.
    void build(String profile, UUID generation) {
        if (!TransactionSynchronizationManager.isActualTransactionActive())
            throw new IllegalStateException("Backfill requires a transaction");
        jdbc.execute(
                "LOCK TABLE tracks, audio_fingerprints, fingerprint_index_metadata, fingerprint_projection IN SHARE MODE NOWAIT");
        if (Boolean.TRUE.equals(jdbc.queryForObject(
                "SELECT EXISTS(SELECT 1 FROM fingerprint_generation WHERE rocks_only)", Boolean.class)))
            throw new IllegalStateException("Cannot rebuild from retired SQL data");
        if (Boolean.TRUE.equals(jdbc.queryForObject(
                "SELECT EXISTS(SELECT 1 FROM fingerprint_index_metadata WHERE profile_id<>?)", Boolean.class, profile)))
            throw new IllegalStateException("Mixed or incompatible fingerprint profiles");
        jdbc.update("""
            INSERT INTO fingerprint_projection(track_id)
            SELECT track_id FROM fingerprint_index_metadata ORDER BY track_id
            ON CONFLICT(track_id) DO NOTHING
            """);
        jdbc.update("UPDATE fingerprint_projection SET pending=NULL WHERE pending IS NOT NULL");
        writeTracks();
        writePostings();
        store.finishBuild();
        jdbc.update("DELETE FROM fingerprint_generation");
        jdbc.update("INSERT INTO fingerprint_generation(singleton,generation) VALUES (1,?)", generation);
    }

    private void writeTracks() {
        stream("""
            SELECT p.track_id,p.index_id,p.revision,m.fingerprint_count,a.actual,a.hashes
            FROM fingerprint_projection p
            LEFT JOIN fingerprint_index_metadata m USING(track_id)
            FULL JOIN (SELECT track_id,count(*) actual,array_agg(DISTINCT hash::int ORDER BY hash::int) hashes
                       FROM audio_fingerprints GROUP BY track_id) a USING(track_id)
            """, 32, row -> {
            UUID uuid = row.getObject(1, UUID.class);
            if (uuid == null || row.getLong(4) != row.getLong(5))
                throw new IllegalStateException("Missing metadata or wrong count for " + uuid);
            int id = row.getInt(2);
            var array = row.getArray(6);
            List<Integer> hashes = array == null ? List.of() : Arrays.asList((Integer[]) array.getArray());
            byte[] reverse = RocksFingerprintIndex.reverse(row.getLong(3), row.getInt(5), hashes);
            store.read(snapshot -> {
                try (var batch = new WriteBatch()) {
                    batch.put(store.metadata, key(id), key(uuid));
                    batch.put(store.tracks, key(uuid), reverse);
                    store.commit(batch);
                }
                return null;
            });
            store.read(snapshot -> {
                if (!Arrays.equals(store.get(snapshot, store.metadata, key(id)), key(uuid))
                        || !Arrays.equals(store.get(snapshot, store.tracks, key(uuid)), reverse))
                    throw new IllegalStateException("Invalid reverse index for " + uuid);
                return null;
            });
        });
    }

    private void writePostings() {
        var groups = new PostingGroups();
        stream("""
            SELECT f.hash,p.index_id,f.anchor_offset_ms FROM audio_fingerprints f
            JOIN fingerprint_projection p USING(track_id)
            ORDER BY f.hash,p.index_id,f.anchor_offset_ms
            """, 16384, groups);
        groups.flush();
    }

    private void stream(String sql, int fetchSize, RowCallbackHandler consumer) {
        jdbc.query(
                connection -> {
                    var statement = connection.prepareStatement(sql);
                    statement.setFetchSize(fetchSize);
                    return statement;
                },
                consumer);
    }

    private final class PostingGroups implements RowCallbackHandler {
        private final List<byte[]> keys = new ArrayList<>();
        private final List<List<Posting>> lists = new ArrayList<>();
        private int current = -1;
        private int rows;

        @Override
        public void processRow(ResultSet row) throws SQLException {
            int hash = row.getInt(1);
            if (hash < 0 || hash >= 1 << 30) throw new IllegalStateException("Invalid fingerprint hash");
            if (hash != current) {
                if (rows >= 65536 || keys.size() >= 8192) flush();
                keys.add(key(hash));
                lists.add(new ArrayList<>());
                current = hash;
            }
            lists.getLast().add(new Posting(row.getInt(2), row.getInt(3)));
            rows++;
        }

        void flush() {
            if (keys.isEmpty()) return;
            store.read(snapshot -> {
                try (var batch = new WriteBatch()) {
                    for (int i = 0; i < keys.size(); i++)
                        batch.put(store.postings, keys.get(i), PostingCodec.encode(lists.get(i)));
                    store.commit(batch);
                }
                return null;
            });
            store.read(snapshot -> {
                var actual = store.getAll(snapshot, store.postings, keys);
                for (int i = 0; i < keys.size(); i++) {
                    if (!lists.get(i).equals(PostingCodec.decode(actual.get(i))))
                        throw new IllegalStateException("Backfill verification failed");
                }
                return null;
            });
            keys.clear();
            lists.clear();
            rows = 0;
        }
    }
}
