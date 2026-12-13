package com.norbertfila.hashtune.repository.fingerprint;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.mockito.Mockito.anyString;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

import com.norbertfila.hashtune.configuration.AudioProperties;
import com.norbertfila.hashtune.configuration.AudioSafetyProperties;
import com.norbertfila.hashtune.service.fingerprint.AudioRecognitionEngine.InputAudio;
import com.norbertfila.hashtune.service.fingerprint.AudioRecognitionEngine.RecognitionResult;
import com.norbertfila.hashtune.service.fingerprint.FingerprintProfile;
import com.norbertfila.hashtune.service.fingerprint.SpectralAudioRecognitionEngine;
import com.norbertfila.hashtune.service.storage.ObjectStoragePort;
import com.norbertfila.hashtune.telemetry.PipelineStage;
import com.norbertfila.hashtune.telemetry.PipelineTelemetry;
import io.micrometer.core.instrument.composite.CompositeMeterRegistry;
import io.micrometer.observation.ObservationRegistry;
import java.io.PrintWriter;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Locale;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.context.ActiveProfiles;

@ActiveProfiles("test")
@SpringBootTest(
        properties = {
            "spring.datasource.url=${PILOT_URL}",
            "spring.datasource.username=",
            "spring.jpa.hibernate.ddl-auto=none",
            "spring.flyway.enabled=false",
            "app.indexing.worker-enabled=false"
        })
@EnabledIfEnvironmentVariable(named = "PILOT_URL", matches = "jdbc:postgresql://127[.]0[.]0[.]1:.*")
class RecognitionComparisonTest {
    @Autowired
    JdbcTemplate jdbc;

    @Autowired
    FingerprintRepositoryAdapter sql;

    private static final String BUFFERS = """
            FROM pg_buffercache WHERE reldatabase=(SELECT oid FROM pg_database WHERE datname=current_database())
            AND relfilenode IN (SELECT pg_relation_filenode('audio_fingerprints'::regclass)
            UNION ALL SELECT pg_relation_filenode(indexrelid) FROM pg_index WHERE indrelid='audio_fingerprints'::regclass)
            """;
    private final Path root = Path.of(System.getenv("PILOT_DIR"));
    private final AudioProperties audio = new AudioProperties();
    private final ObjectStoragePort storage = mock(ObjectStoragePort.class);
    private final LookupTimer timer = new LookupTimer();

    @Test
    void compare() throws Exception {
        audio.setFfmpegBinary("ffmpeg");
        audio.getFingerprint().setMaxPeaksPerSecond(20);
        audio.getFingerprint().setFanOut(10);
        var profile = new FingerprintProfile(audio);
        assertEquals(
                jdbc.queryForObject("SELECT DISTINCT profile_id FROM fingerprint_index_metadata", String.class),
                profile.id());
        var clips = root.resolve("pilot-clips");
        when(storage.get(anyString(), anyString()))
                .thenAnswer(call -> Files.newInputStream(clips.resolve(call.<String>getArgument(1))));
        try (var files = Files.list(clips);
                var out = new PrintWriter(Files.newBufferedWriter(root.resolve("recognition.csv")))) {
            var paths =
                    files.filter(p -> p.toString().endsWith(".wav")).sorted().toList();
            assertFalse(paths.isEmpty());
            out.println("clip,engine,cache,total_ms,lookup_ms,track,confidence,offset,hits,cluster");
            compareClip(paths.getFirst(), profile, false, null);
            for (int i = 0; i < paths.size(); i++) compareClip(paths.get(i), profile, i % 2 == 0, out);
        }
    }

    private void compareClip(Path path, FingerprintProfile profile, boolean sqlFirst, PrintWriter out) {
        String file = path.getFileName().toString();
        var input = new InputAudio("clips", file, file, "");
        RecognitionResult expected = null;
        for (boolean postgres : new boolean[] {sqlFirst, !sqlFirst}) {
            if (postgres) evictSqlBuffers();
            try (var store = postgres ? null : new RocksDbStore(root.resolve("base"), profile.id(), false)) {
                var engine = new SpectralAudioRecognitionEngine(
                        storage, audio, new AudioSafetyProperties(), postgres ? sql : rocks(store, profile), timer);
                for (String cache : List.of("cold", "warm")) {
                    timer.lookup = 0;
                    long start = System.nanoTime();
                    var result = engine.recognize(input);
                    double elapsed = (System.nanoTime() - start) / 1e6;
                    if (out != null) {
                        out.printf(
                                Locale.ROOT,
                                "%s,%s,%s,%.3f,%.3f,%s,%s,%d,%d,%d%n",
                                file,
                                postgres ? "postgres" : "rocks",
                                cache,
                                elapsed,
                                timer.lookup / 1e6,
                                result.trackId(),
                                result.confidence(),
                                result.matchedAtMs(),
                                result.hashMatches(),
                                result.offsetClusterSize());
                        out.flush();
                    }
                    if (expected == null) expected = result;
                    assertEquals(expected, result, file);
                }
            }
        }
    }

    private FingerprintRepository rocks(RocksDbStore store, FingerprintProfile profile) {
        var index = new RocksFingerprintIndex(store);
        return new RocksDbFingerprintRepository(jdbc, index, new FingerprintProjection(jdbc, index), profile);
    }

    private void evictSqlBuffers() {
        for (int attempt = 0; attempt < 3; attempt++) {
            jdbc.queryForList("SELECT pg_buffercache_evict(bufferid) " + BUFFERS);
            if (jdbc.queryForObject("SELECT count(*) " + BUFFERS, Integer.class) == 0) return;
        }
        throw new IllegalStateException("Could not evict fingerprint buffers from the isolated SQL fixture");
    }

    private static class LookupTimer extends PipelineTelemetry {
        long lookup;

        LookupTimer() {
            super(new CompositeMeterRegistry(), ObservationRegistry.NOOP);
        }

        @Override
        public <T, E extends Exception> T measure(String operation, PipelineStage stage, Work<T, E> work) throws E {
            long start = System.nanoTime();
            T result = super.measure(operation, stage, work);
            if (stage == PipelineStage.LOOKUP) lookup += System.nanoTime() - start;
            return result;
        }
    }
}
