package com.norbertfila.hashtune.service.fingerprint;

import com.norbertfila.hashtune.configuration.AudioProperties;
import com.norbertfila.hashtune.configuration.AudioSafetyProperties;
import com.norbertfila.hashtune.entity.fingerprint.FingerprintOccurrence;
import com.norbertfila.hashtune.repository.fingerprint.FingerprintRepository;
import com.norbertfila.hashtune.repository.fingerprint.FingerprintRepository.FingerprintMatch;
import com.norbertfila.hashtune.service.storage.ObjectStoragePort;
import com.norbertfila.hashtune.telemetry.PipelineStage;
import com.norbertfila.hashtune.telemetry.PipelineTelemetry;
import java.io.InputStream;
import java.util.List;
import java.util.UUID;
import lombok.extern.slf4j.Slf4j;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.stereotype.Component;

@Component
@ConditionalOnProperty(name = "app.audio.engine", havingValue = "spectral")
@Slf4j
public class SpectralAudioRecognitionEngine implements AudioRecognitionEngine {
    private static final long MILLISECONDS_PER_SECOND = 1_000;

    private final ObjectStoragePort storage;
    private final FfmpegAudioDecoder decoder;
    private final SpectralFingerprinting fingerprinting;
    private final FingerprintRepository fingerprints;
    private final FingerprintMatcher matcher;
    private final PipelineTelemetry telemetry;
    private final String profileId;

    public SpectralAudioRecognitionEngine(
            ObjectStoragePort storage,
            AudioProperties audioProperties,
            AudioSafetyProperties safetyProperties,
            FingerprintRepository fingerprints,
            FingerprintProfile profile,
            PipelineTelemetry telemetry) {
        this.telemetry = telemetry;
        profileId = profile.id();
        this.storage = storage;
        this.decoder = new FfmpegAudioDecoder(
                audioProperties.getFfmpegBinary(), safetyProperties.getFfprobeBinary(), safetyProperties);
        this.fingerprinting = new SpectralFingerprinting(
                audioProperties.getFingerprint().getMaxPeaksPerSecond(),
                audioProperties.getFingerprint().getFanOut());
        this.fingerprints = fingerprints;
        this.matcher = new FingerprintMatcher();
    }

    @Override
    public IndexingResult index(UUID trackId, InputAudio audio) {
        DecodedAudio decodedAudio = telemetry.measure("index", PipelineStage.DECODE, () -> decode(audio, "index"));
        List<FingerprintOccurrence> fingerprintOccurrences = fingerprinting.fingerprint(
                new AudioSamples(decodedAudio.samples(), decodedAudio.sampleRate()), "index", telemetry);
        telemetry.measure("index", PipelineStage.FINGERPRINT_WRITE, () -> {
            fingerprints.replace(trackId, fingerprintOccurrences);
            return null;
        });
        return new IndexingResult(
                Math.round(decodedAudio.durationSeconds() * MILLISECONDS_PER_SECOND), fingerprintOccurrences.size());
    }

    @Override
    public RecognitionResult recognize(InputAudio audio) {
        long startedNanos = System.nanoTime();
        long decodeStartedNanos = System.nanoTime();
        DecodedAudio decodedAudio =
                telemetry.measure("recognize", PipelineStage.DECODE, () -> decode(audio, "recognize"));
        long decodeMs = elapsedMs(decodeStartedNanos);
        long fingerprintStartedNanos = System.nanoTime();
        var analysis = fingerprinting.analyze(
                new AudioSamples(decodedAudio.samples(), decodedAudio.sampleRate()), "recognize", telemetry);
        var sampleFingerprints = analysis.fingerprints();
        long fingerprintMs = elapsedMs(fingerprintStartedNanos);
        List<Long> distinctHashes = sampleFingerprints.stream()
                .map(FingerprintOccurrence::hash)
                .distinct()
                .toList();
        long lookupStartedNanos = System.nanoTime();
        List<FingerprintMatch> storedMatches =
                telemetry.measure("recognize", PipelineStage.LOOKUP, () -> fingerprints.findMatches(distinctHashes));
        long lookupMs = elapsedMs(lookupStartedNanos);
        long matchStartedNanos = System.nanoTime();
        FingerprintMatcher.Decision decision = telemetry.measure(
                "recognize", PipelineStage.MATCHING, () -> matcher.diagnose(sampleFingerprints, storedMatches));
        FingerprintMatcher.MatchResult match = decision.match();
        long matchMs = elapsedMs(matchStartedNanos);
        long sampleDurationMs = Math.round(decodedAudio.durationSeconds() * MILLISECONDS_PER_SECOND);
        RecognitionTelemetry.recordDecision(
                telemetry, decision, storedMatches, distinctHashes.size(), analysis, sampleDurationMs, profileId);
        if ("benchmark".equals(org.slf4j.MDC.get("traffic")))
            log.atInfo()
                    .addKeyValue("event", "recognition.benchmark")
                    .addKeyValue("sample_duration_ms", sampleDurationMs)
                    .addKeyValue("fingerprint_count", sampleFingerprints.size())
                    .addKeyValue("distinct_hash_count", distinctHashes.size())
                    .addKeyValue("db_rows_fetched", storedMatches.size())
                    .addKeyValue("decode_ms", decodeMs)
                    .addKeyValue("fingerprint_ms", fingerprintMs)
                    .addKeyValue("lookup_ms", lookupMs)
                    .addKeyValue("match_ms", matchMs)
                    .addKeyValue("engine_total_ms", elapsedMs(startedNanos))
                    .addKeyValue("matched", match.trackId() != null)
                    .log("Recognition benchmark");
        if (match.trackId() == null) {
            return RecognitionResult.noMatch(sampleDurationMs);
        }
        return new RecognitionResult(
                true,
                match.trackId(),
                match.confidence(),
                match.matchedAtMs(),
                sampleDurationMs,
                match.hashMatches(),
                match.offsetClusterSize());
    }

    private long elapsedMs(long startedNanos) {
        return (System.nanoTime() - startedNanos) / 1_000_000;
    }

    private DecodedAudio decode(InputAudio audio, String operation) {
        try (InputStream content = storage.get(audio.bucket(), audio.objectKey())) {
            return decoder.decode(content, operation, telemetry);
        } catch (java.io.IOException exception) {
            throw new IllegalStateException("Could not close audio input", exception);
        }
    }
}
