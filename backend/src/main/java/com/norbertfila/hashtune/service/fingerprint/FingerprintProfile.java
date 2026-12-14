package com.norbertfila.hashtune.service.fingerprint;

import com.norbertfila.hashtune.configuration.AudioProperties;
import com.norbertfila.hashtune.repository.fingerprint.FingerprintProfileIdProvider;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.HexFormat;
import java.util.Map;
import java.util.TreeMap;
import org.springframework.stereotype.Component;

@Component
public class FingerprintProfile implements FingerprintProfileIdProvider {
    // Increment when algorithm semantics change without a parameter change.
    public static final String ALGORITHM_VERSION = "spectral-v1";
    private final Map<String, Object> parameters;
    private final String id;

    public FingerprintProfile(AudioProperties properties) {
        var values = new TreeMap<String, Object>();
        values.put("algorithm", ALGORITHM_VERSION);
        values.put("sampleRate", CanonicalAudioFormat.SAMPLE_RATE);
        values.put("channels", CanonicalAudioFormat.CHANNEL_COUNT);
        values.put("fftWindow", SpectrumAnalyzer.FFT_WINDOW_SIZE);
        values.put("frameHop", SpectrumAnalyzer.FRAME_HOP_SIZE);
        values.put("maxPeaksPerSecond", properties.getFingerprint().getMaxPeaksPerSecond());
        values.put("fanOut", properties.getFingerprint().getFanOut());
        values.put("minFrequency", SpectralPeakExtractor.MIN_FREQUENCY_HZ);
        values.put("maxFrequency", SpectralPeakExtractor.MAX_FREQUENCY_HZ);
        values.put("amplitudeThresholdDb", SpectralPeakExtractor.MIN_AMPLITUDE_DB);
        values.put("timeNeighbourhood", SpectralPeakExtractor.TIME_NEIGHBOURHOOD);
        values.put("frequencyNeighbourhood", SpectralPeakExtractor.FREQUENCY_NEIGHBOURHOOD);
        values.put("targetMinMs", FingerprintEncoder.TARGET_MINIMUM_MS);
        values.put("targetMaxMs", FingerprintEncoder.TARGET_MAXIMUM_MS);
        values.put("frequencyBits", FingerprintHash.FREQUENCY_BITS);
        values.put("timeDeltaBits", FingerprintHash.TIME_DELTA_BITS);
        values.put("timeBucketMs", FingerprintHash.TIME_BUCKET_MS);
        parameters = Map.copyOf(values);
        id = digest(values.toString());
    }

    @Override
    public String id() {
        return id;
    }

    public Map<String, Object> parameters() {
        return parameters;
    }

    public Map<String, Object> matching() {
        return Map.of(
                "algorithm",
                "offset-cluster-v1",
                "offsetBucketMs",
                FingerprintMatcher.OFFSET_BUCKET_SIZE_MS,
                "minimumCluster",
                FingerprintMatcher.MINIMUM_OFFSET_CLUSTER_SIZE,
                "minimumConfidence",
                FingerprintMatcher.MINIMUM_CONFIDENCE,
                "offsetBinCount",
                FingerprintMatcher.OFFSET_BIN_COUNT,
                "minimumSignificance",
                FingerprintMatcher.MINIMUM_SIGNIFICANCE);
    }

    public static String digest(String value) {
        try {
            return HexFormat.of()
                    .formatHex(MessageDigest.getInstance("SHA-256").digest(value.getBytes(StandardCharsets.UTF_8)));
        } catch (NoSuchAlgorithmException failure) {
            throw new IllegalStateException("SHA-256 unavailable", failure);
        }
    }
}
