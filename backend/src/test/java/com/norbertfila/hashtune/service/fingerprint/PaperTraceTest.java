package com.norbertfila.hashtune.service.fingerprint;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.norbertfila.hashtune.configuration.AudioProperties;
import com.norbertfila.hashtune.configuration.AudioSafetyProperties;
import com.norbertfila.hashtune.entity.fingerprint.FingerprintOccurrence;
import com.norbertfila.hashtune.repository.fingerprint.FingerprintRepository.FingerprintMatch;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable;
import tools.jackson.databind.ObjectMapper;

/** Offline illustration fixture. Run through paper/scripts/dsp/refresh.py. */
@EnabledIfEnvironmentVariable(named = "HASHTUNE_PAPER_TRACE_DIR", matches = ".+")
class PaperTraceTest {
    private static final int RATE = 20;
    private static final int FAN = 10;
    private final Path directory = Path.of(System.getenv("HASHTUNE_PAPER_TRACE_DIR"));
    private final SpectralFingerprinting engine = new SpectralFingerprinting(RATE, FAN);

    private AudioSamples decode(String name) throws Exception {
        try (var stream = Files.newInputStream(directory.resolve(name + ".wav"))) {
            var audio = new FfmpegAudioDecoder("ffmpeg", "ffprobe", new AudioSafetyProperties()).decode(stream);
            return new AudioSamples(audio.samples(), audio.sampleRate());
        }
    }

    @Test
    void exportTrace() throws Exception {
        var trace = new LinkedHashMap<String, Object>();
        var properties = new AudioProperties();
        properties.getFingerprint().setMaxPeaksPerSecond(RATE);
        properties.getFingerprint().setFanOut(FAN);
        var profile = new FingerprintProfile(properties);
        trace.put("profile", profile.id());
        trace.put("parameters", profile.parameters());
        trace.put("matching", profile.matching());
        var audio = decode("query");
        var centered = new AudioPreprocessor().preprocess(audio);
        var analyzer = new SpectrumAnalyzer();
        var spectrum = analyzer.analyze(centered);
        var peaks = new SpectralPeakExtractor(RATE).extract(spectrum);
        var encoded = new FingerprintEncoder(FAN).encode(peaks);
        assertEquals(engine.fingerprint(audio), encoded);
        trace.put("query", audio.values());
        trace.put("frames", spectrum.frames());
        trace.put("peaks", peaks);
        // Keep all qualifying maxima by lifting only the final budget.
        trace.put("maxima", new SpectralPeakExtractor(1_000_000).extract(spectrum));
        trace.put("occurrences", encoded);
        // Recover the coefficients using the analyzer's own window factory.
        var factory = SpectrumAnalyzer.class.getDeclaredMethod("createHanningWindow");
        factory.setAccessible(true);
        trace.put("window", factory.invoke(analyzer));

        // Identify the exact source peaks of each emitted occurrence by replaying
        // the production encoder on each pair. Require equality in emission order.
        var pairs = new ArrayList<int[]>();
        var encoder = new FingerprintEncoder(FAN);
        for (int i = 0; i < peaks.size(); i++) {
            int count = 0;
            for (int j = i + 1; j < peaks.size() && count < FAN; j++) {
                var one = encoder.encode(List.of(peaks.get(i), peaks.get(j)));
                if (one.isEmpty()) continue;
                assertEquals(encoded.get(pairs.size()), one.getFirst());
                pairs.add(new int[] {i, j});
                count++;
            }
        }
        assertEquals(encoded.size(), pairs.size());
        trace.put("pairs", pairs);

        var stored = new ArrayList<FingerprintMatch>();
        var queries = new HashMap<Long, List<Integer>>();
        for (FingerprintOccurrence q : encoded)
            queries.computeIfAbsent(q.hash(), ignored -> new ArrayList<>()).add(q.anchorOffsetMs());
        var ids = Map.of("reference", new UUID(0, 1), "control", new UUID(0, 2));
        for (String name : List.of("reference", "control")) {
            var track = decode(name);
            if (name.equals("reference")) trace.put(name, track.values());
            for (var hit : engine.fingerprint(track))
                if (queries.containsKey(hit.hash()))
                    stored.add(new FingerprintMatch(hit.hash(), ids.get(name), hit.anchorOffsetMs()));
        }
        var matcher = new FingerprintMatcher();
        var decision = matcher.diagnose(encoded, stored);
        assertEquals(matcher.match(encoded, stored), decision.match());
        assertEquals(ids.get("reference"), decision.match().trackId());
        assertEquals(2, decision.candidateCount());
        var controlOnly = matcher.match(
                encoded,
                stored.stream()
                        .filter(hit -> hit.trackId().equals(ids.get("control")))
                        .toList());
        assertEquals(ids.get("control"), controlOnly.trackId());
        assertTrue(decision.candidates().contains(controlOnly));
        trace.put("controlOnly", controlOnly);
        trace.put("decision", decision);
        trace.put("ids", ids);
        trace.put("stored", stored);
        // Replay the join for plotting. The matcher exposes only summary counts.
        for (var candidate : decision.candidates()) {
            var votes = new ArrayList<long[]>();
            var counts = new HashMap<Long, Integer>();
            for (var row : stored) {
                if (!row.trackId().equals(candidate.trackId())) continue;
                for (int q : queries.get(row.hash())) {
                    long bin = Math.floorDiv(row.anchorOffsetMs() - (long) q, FingerprintMatcher.OFFSET_BUCKET_SIZE_MS);
                    votes.add(new long[] {q, row.anchorOffsetMs(), bin});
                    counts.merge(bin, 1, Integer::sum);
                }
            }
            assertEquals(candidate.hashMatches(), votes.size());
            assertEquals(
                    candidate.offsetClusterSize(),
                    counts.get(candidate.matchedAtMs() / FingerprintMatcher.OFFSET_BUCKET_SIZE_MS));
            assertTrue(counts.values().stream().allMatch(n -> n <= candidate.offsetClusterSize()));
            trace.put(candidate.trackId().toString(), votes);
        }
        new ObjectMapper().writeValue(directory.resolve("trace.json").toFile(), trace);
    }
}
