package com.norbertfila.hashtune.service.fingerprint;

import com.norbertfila.hashtune.entity.fingerprint.FingerprintOccurrence;
import com.norbertfila.hashtune.telemetry.PipelineTelemetry;
import java.util.List;

public final class SpectralFingerprinting {
    private final AudioPreprocessor preprocessor = new AudioPreprocessor();
    private final SpectrumAnalyzer spectrumAnalyzer = new SpectrumAnalyzer();
    private final SpectralPeakExtractor peakExtractor;
    private final FingerprintEncoder fingerprintEncoder;

    public SpectralFingerprinting() {
        this(30, 20);
    }

    public SpectralFingerprinting(int maxPeaksPerSecond, int fanOut) {
        this.peakExtractor = new SpectralPeakExtractor(maxPeaksPerSecond);
        this.fingerprintEncoder = new FingerprintEncoder(fanOut);
    }

    public List<FingerprintOccurrence> fingerprint(double[] samples, int sampleRate) {
        return fingerprint(new AudioSamples(samples, sampleRate));
    }

    public List<FingerprintOccurrence> fingerprint(AudioSamples audio) {
        return fingerprint(audio, "test", PipelineTelemetry.NOOP);
    }

    public List<FingerprintOccurrence> fingerprint(AudioSamples audio, String operation, PipelineTelemetry telemetry) {
        long started = System.nanoTime();
        AudioSamples preprocessedAudio =
                telemetry.measure(operation, "preprocessing", () -> preprocessor.preprocess(audio));
        SpectrumFrames spectrum =
                telemetry.measure(operation, "fft", () -> spectrumAnalyzer.analyze(preprocessedAudio));
        List<SpectralPeak> peaks = telemetry.measure(operation, "peaks", () -> peakExtractor.extract(spectrum));
        List<FingerprintOccurrence> result =
                telemetry.measure(operation, "encoding", () -> fingerprintEncoder.encode(peaks));
        double seconds = audio.values().length / (double) audio.sampleRate();
        telemetry.amount("hashtune.audio.duration.seconds", operation, seconds);
        telemetry.amount(
                "hashtune.fingerprint.frames", operation, spectrum.frames().size());
        telemetry.amount("hashtune.fingerprint.peaks", operation, peaks.size());
        telemetry.amount("hashtune.fingerprint.generated", operation, result.size());
        if (seconds > 0) {
            telemetry.amount("hashtune.fingerprint.density", operation, result.size() / seconds);
            telemetry.amount(
                    "hashtune.fingerprint.realtime.ratio", operation, (System.nanoTime() - started) / 1e9 / seconds);
        }
        if (result.isEmpty()) telemetry.count("hashtune.fingerprint.empty", operation, "empty");
        return result;
    }
}
