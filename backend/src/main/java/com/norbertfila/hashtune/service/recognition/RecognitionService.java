package com.norbertfila.hashtune.service.recognition;

import com.norbertfila.hashtune.configuration.StorageProperties;
import com.norbertfila.hashtune.entity.identity.ExternalIdentity;
import com.norbertfila.hashtune.entity.recognition.Recognition;
import com.norbertfila.hashtune.entity.recognition.RecognitionSource;
import com.norbertfila.hashtune.entity.recognition.RecognitionStatus;
import com.norbertfila.hashtune.entity.track.Track;
import com.norbertfila.hashtune.exceptions.ErrorCode;
import com.norbertfila.hashtune.exceptions.application.InvalidAudioException;
import com.norbertfila.hashtune.exceptions.application.ResourceNotFoundException;
import com.norbertfila.hashtune.exceptions.application.TooManyRequestsException;
import com.norbertfila.hashtune.repository.recognition.RecognitionRepository;
import com.norbertfila.hashtune.repository.track.TrackRepository;
import com.norbertfila.hashtune.security.RecognitionConcurrencyLimiter;
import com.norbertfila.hashtune.security.AdministratorAccess;
import com.norbertfila.hashtune.service.audio.AudioInput;
import com.norbertfila.hashtune.service.fingerprint.AudioRecognitionEngine;
import com.norbertfila.hashtune.service.storage.ObjectStoragePort;
import com.norbertfila.hashtune.service.validation.AudioUploadValidator;
import com.norbertfila.hashtune.telemetry.PipelineStage;
import com.norbertfila.hashtune.telemetry.PipelineTelemetry;
import java.io.IOException;
import java.io.InputStream;
import java.time.Instant;
import java.util.List;
import java.util.UUID;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

@Service
@RequiredArgsConstructor
@Slf4j
public class RecognitionService {
    private final RecognitionRepository recognitions;
    private final RecognitionConcurrencyLimiter concurrencyLimiter;
    private final TrackRepository tracks;
    private final ObjectStoragePort storage;
    private final AudioRecognitionEngine engine;
    private final StorageProperties storageProperties;
    private final AudioUploadValidator audioUploadValidator;
    private final PipelineTelemetry telemetry;

    private enum Mode {
        FINAL,
        PROBE,
        BENCHMARK;

        boolean persist(boolean matched) {
            return this == FINAL || this == PROBE && matched;
        }
    }

    @Transactional
    public Recognition recognize(ExternalIdentity owner, AudioInput file, RecognitionSource source) {
        return process(owner, file, source, Mode.FINAL);
    }

    @Transactional
    public Recognition probe(ExternalIdentity owner, AudioInput file, RecognitionSource source) {
        return process(owner, file, source, Mode.PROBE);
    }

    @Transactional(readOnly = true)
    public Recognition benchmark(ExternalIdentity owner, AudioInput file) {
        return process(owner, file, RecognitionSource.AUDIO_FILE, Mode.BENCHMARK);
    }

    private Recognition process(ExternalIdentity owner, AudioInput file, RecognitionSource source, Mode mode) {
        String operation = mode.name().toLowerCase(java.util.Locale.ROOT) + "_"
                + source.name().toLowerCase(java.util.Locale.ROOT);
        UUID recognitionId = UUID.randomUUID();
        try (var correlation = org.slf4j.MDC.putCloseable("recognition_id", recognitionId.toString());
                var sourceContext = org.slf4j.MDC.putCloseable("source", source.name());
                var modeContext = org.slf4j.MDC.putCloseable("mode", mode.name());
                var traffic =
                        org.slf4j.MDC.putCloseable("traffic", mode == Mode.BENCHMARK ? "benchmark" : "application")) {
            return telemetry.request(
                    "recognition",
                    operation,
                    file == null ? 0 : file.size(),
                    () -> processLimited(owner, file, source, mode, recognitionId),
                    result -> result.status() == RecognitionStatus.MATCHED ? "matched" : "no_match");
        }
    }

    private Recognition processLimited(
            ExternalIdentity owner, AudioInput file, RecognitionSource source, Mode mode, UUID recognitionId) {
        boolean admin = AdministratorAccess.isCurrentUserAdmin();
        if (!admin && !concurrencyLimiter.tryAcquire(owner)) {
            telemetry.count("hashtune.recognition.limited", "concurrency", "rejected");
            throw new TooManyRequestsException(java.time.Duration.ofSeconds(1));
        }
        try {
            return processAudio(owner, file, source, mode, recognitionId);
        } finally {
            if (!admin) concurrencyLimiter.release(owner);
        }
    }

    private Recognition processAudio(
            ExternalIdentity owner, AudioInput file, RecognitionSource source, Mode mode, UUID recognitionId) {
        telemetry.measure("recognize", PipelineStage.VALIDATION, () -> {
            audioUploadValidator.validate(file);
            return null;
        });
        String key = "samples/" + recognitionId + "/" + safeName(file.originalFilename());
        String recordingKey = "microphone-recordings/" + recognitionId + "/" + safeName(file.originalFilename());
        long started = System.currentTimeMillis();
        try {
            try (InputStream input = file.open()) {
                storage.put(storageProperties.getTempBucket(), key, input, file.size(), file.contentType());
            }
            AudioRecognitionEngine.RecognitionResult result = engine.recognize(new AudioRecognitionEngine.InputAudio(
                    storageProperties.getTempBucket(), key, file.originalFilename(), ""));
            Track track = result.matched() && result.trackId() != null
                    ? tracks.findById(result.trackId()).orElse(null)
                    : null;
            Recognition entity = new Recognition(
                    recognitionId,
                    owner,
                    track == null ? null : track.id(),
                    result.matched() && track != null ? RecognitionStatus.MATCHED : RecognitionStatus.NO_MATCH,
                    result.matched() && track != null ? result.confidence() : null,
                    result.matched() && track != null ? result.matchedAtMs() : null,
                    source,
                    result.sampleDurationMs(),
                    System.currentTimeMillis() - started,
                    source == RecognitionSource.MICROPHONE && mode.persist(result.matched()) ? recordingKey : null,
                    source == RecognitionSource.MICROPHONE && mode.persist(result.matched())
                            ? file.contentType()
                            : null,
                    source == RecognitionSource.MICROPHONE && mode.persist(result.matched())
                            ? safeName(file.originalFilename())
                            : null,
                    Instant.now());
            boolean shouldPersist = mode.persist(entity.status() == RecognitionStatus.MATCHED);
            if (!shouldPersist) return entity;
            if (entity.recordingObjectKey() != null) {
                try (InputStream recording = storage.get(storageProperties.getTempBucket(), key)) {
                    storage.put(
                            storageProperties.getAudioBucket(),
                            entity.recordingObjectKey(),
                            recording,
                            file.size(),
                            entity.recordingContentType());
                }
            }
            return recognitions.save(entity);
        } catch (IOException exception) {
            throw new InvalidAudioException(ErrorCode.INVALID_AUDIO, "Could not read audio sample");
        } finally {
            cleanupSample(key);
        }
    }

    public List<Recognition> history(ExternalIdentity owner, int limit, int offset) {
        return recognitions.findLatest(owner, Math.min(limit, 100), Math.max(offset, 0));
    }

    public Track track(UUID id) {
        return tracks.findById(id).orElse(null);
    }

    public Recording recording(ExternalIdentity owner, UUID id) {
        Recognition recognition = recognitions
                .findById(owner, id)
                .orElseThrow(() -> new ResourceNotFoundException(ErrorCode.RECORDING_NOT_FOUND, "Recording not found"));
        if (recognition.recordingObjectKey() == null) {
            throw new ResourceNotFoundException(ErrorCode.RECORDING_NOT_FOUND, "Recording not found");
        }
        return new Recording(
                storage.get(storageProperties.getAudioBucket(), recognition.recordingObjectKey()),
                recognition.recordingContentType() == null
                        ? "application/octet-stream"
                        : recognition.recordingContentType(),
                recognition.recordingFileName() == null ? "microphone-recording" : recognition.recordingFileName());
    }

    @Transactional
    public void clearHistory(ExternalIdentity owner) {
        recognitions.findAll(owner).stream()
                .map(Recognition::recordingObjectKey)
                .filter(java.util.Objects::nonNull)
                .forEach(this::deleteRecording);
        recognitions.deleteAll(owner);
    }

    private String safeName(String name) {
        return name == null ? "sample" : name.replaceAll("[^a-zA-Z0-9._-]", "_");
    }

    private void cleanupSample(String key) {
        try {
            storage.delete(storageProperties.getTempBucket(), key);
        } catch (RuntimeException cleanupFailure) {
            telemetry.count("hashtune.cleanup.failures", "recognition_sample", "error");
            log.warn("Could not clean up recognition sample", cleanupFailure);
        }
    }

    private void deleteRecording(String key) {
        try {
            storage.delete(storageProperties.getAudioBucket(), key);
        } catch (RuntimeException cleanupFailure) {
            telemetry.count("hashtune.cleanup.failures", "recording", "error");
            log.warn("Could not clean up microphone recording", cleanupFailure);
        }
    }

    public record Recording(InputStream content, String contentType, String fileName) {}
}
