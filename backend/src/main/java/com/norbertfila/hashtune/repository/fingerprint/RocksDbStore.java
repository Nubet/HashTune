package com.norbertfila.hashtune.repository.fingerprint;

import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.List;
import org.rocksdb.ColumnFamilyDescriptor;
import org.rocksdb.ColumnFamilyHandle;
import org.rocksdb.ColumnFamilyOptions;
import org.rocksdb.CompressionType;
import org.rocksdb.DBOptions;
import org.rocksdb.ReadOptions;
import org.rocksdb.RocksDB;
import org.rocksdb.RocksDBException;
import org.rocksdb.Statistics;
import org.rocksdb.WriteBatch;
import org.rocksdb.WriteOptions;

final class RocksDbStore implements AutoCloseable {
    static {
        RocksDB.loadLibrary();
    }

    private final DBOptions options = new DBOptions();
    private final ColumnFamilyOptions columns =
            new ColumnFamilyOptions().setCompressionType(CompressionType.ZSTD_COMPRESSION);
    private final WriteOptions writes = new WriteOptions().setSync(true);
    private final List<ColumnFamilyHandle> handles = new ArrayList<>();
    private RocksDB db;
    final ColumnFamilyHandle metadata;
    final ColumnFamilyHandle postings;
    final ColumnFamilyHandle tracks;

    RocksDbStore(Path directory, String profile, boolean create) {
        this(directory, profile, create, null);
    }

    RocksDbStore(Path directory, String profile, boolean create, Statistics statistics) {
        try {
            if (statistics != null) options.setStatistics(statistics);
            if (create) java.nio.file.Files.createDirectories(directory);
            options.setCreateIfMissing(create)
                    .setCreateMissingColumnFamilies(create)
                    .setErrorIfExists(create);
            var descriptors = List.of("default", "postings", "track_hashes").stream()
                    .map(name -> new ColumnFamilyDescriptor(name.getBytes(StandardCharsets.UTF_8), columns))
                    .toList();
            db = RocksDB.open(options, directory.toString(), descriptors, handles);
            metadata = handles.get(0);
            postings = handles.get(1);
            tracks = handles.get(2);
            byte[] key = "profile".getBytes(StandardCharsets.UTF_8);
            byte[] version = ("v1/" + profile).getBytes(StandardCharsets.UTF_8);
            if (create) db.put(metadata, writes, key, version);
            if (!Arrays.equals(version, db.get(metadata, key)))
                throw new IllegalStateException("Fingerprint profile or format mismatch");
        } catch (RocksDBException | RuntimeException | java.io.IOException e) {
            close();
            throw new IllegalStateException("Cannot open fingerprint index at " + directory, e);
        }
    }

    interface Read<T> {
        T run(ReadOptions snapshot) throws RocksDBException;
    }

    <T> T read(Read<T> operation) {
        var snapshot = db.getSnapshot();
        try (var options = new ReadOptions().setSnapshot(snapshot)) {
            return operation.run(options);
        } catch (RocksDBException e) {
            throw new IllegalStateException("Fingerprint index operation failed", e);
        } finally {
            db.releaseSnapshot(snapshot);
        }
    }

    byte[] get(ReadOptions options, ColumnFamilyHandle family, byte[] key) throws RocksDBException {
        return db.get(family, options, key);
    }

    List<byte[]> getAll(ReadOptions options, ColumnFamilyHandle family, List<byte[]> keys) throws RocksDBException {
        if (keys.isEmpty()) return List.of();
        return db.multiGetAsList(options, Collections.nCopies(keys.size(), family), keys);
    }

    void commit(WriteBatch batch) throws RocksDBException {
        db.write(writes, batch);
    }

    void finishBuild() {
        try (var flush = new org.rocksdb.FlushOptions().setWaitForFlush(true)) {
            db.flush(flush, handles);
            for (var handle : handles) db.compactRange(handle);
        } catch (RocksDBException e) {
            throw new IllegalStateException("Cannot finalize fingerprint index", e);
        }
    }

    @Override
    public void close() {
        handles.forEach(ColumnFamilyHandle::close);
        if (db != null) db.close();
        writes.close();
        columns.close();
        options.close();
    }
}
