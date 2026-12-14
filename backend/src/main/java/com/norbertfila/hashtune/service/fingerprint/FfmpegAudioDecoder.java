package com.norbertfila.hashtune.service.fingerprint;

import com.norbertfila.hashtune.configuration.AudioSafetyProperties;
import com.norbertfila.hashtune.exceptions.ErrorCode;
import com.norbertfila.hashtune.exceptions.audio.AudioInputRejectedException;
import com.norbertfila.hashtune.telemetry.PipelineStage;
import com.norbertfila.hashtune.telemetry.PipelineTelemetry;
import java.io.IOException;
import java.io.InputStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;

@lombok.extern.slf4j.Slf4j
final class FfmpegAudioDecoder {
    private final String ffmpegBinary;
    private final AudioProbe probe;
    private final AudioSafetyProperties safetyProperties;

    FfmpegAudioDecoder(String ffmpegBinary, String ffprobeBinary, AudioSafetyProperties safetyProperties) {
        this.ffmpegBinary = ffmpegBinary;
        this.probe = new AudioProbe(ffprobeBinary, safetyProperties.getProbeTimeoutMs());
        this.safetyProperties = safetyProperties;
    }

    DecodedAudio decode(InputStream audio) {
        return decode(audio, "test", PipelineTelemetry.NOOP);
    }

    DecodedAudio decode(InputStream audio, String operation, PipelineTelemetry telemetry) {
        Path inputFile = null;
        try {
            inputFile = Files.createTempFile("hashtune-audio-", ".input");
            Path file = inputFile;
            telemetry.measure(
                    operation,
                    PipelineStage.AUDIO_SPOOL,
                    () -> Files.copy(audio, file, java.nio.file.StandardCopyOption.REPLACE_EXISTING));
            AudioProbe.Result inspected = telemetry.measure(operation, PipelineStage.PROBE, () -> probe.inspect(file));
            telemetry.measure(operation, PipelineStage.AUDIO_VALIDATION, () -> {
                validate(inspected);
                return null;
            });

            byte[] pcmBytes = telemetry.measure(operation, PipelineStage.FFMPEG, () -> {
                Process process = new ProcessBuilder(command(file)).start();
                byte[] output = readProcessOutput(process);
                int exitCode = process.exitValue();
                if (exitCode != 0) {
                    throw new IllegalStateException("FFmpeg could not decode audio");
                }
                return output;
            });
            long decodedDurationMs = pcmBytes.length
                    * 1_000L
                    / (CanonicalAudioFormat.SAMPLE_RATE * CanonicalAudioFormat.CHANNEL_COUNT * 2L);
            if (decodedDurationMs > safetyProperties.getMaxDurationMs()) {
                throw new AudioInputRejectedException(
                        ErrorCode.AUDIO_DURATION_TOO_LONG, "Audio exceeds the maximum allowed duration");
            }
            telemetry.amount("hashtune.audio.pcm.bytes", operation, pcmBytes.length);
            return telemetry.measure(
                    operation,
                    PipelineStage.PCM,
                    () -> Pcm16AudioDecoder.decode(pcmBytes, CanonicalAudioFormat.SAMPLE_RATE));
        } catch (IOException exception) {
            throw new IllegalStateException("Could not decode audio with FFmpeg", exception);
        } finally {
            deleteInputFile(inputFile, operation, telemetry);
        }
    }

    private void validate(AudioProbe.Result result) {
        boolean supportedContainer =
                result.containerNames().stream().anyMatch(safetyProperties.getAllowedContainerNames()::contains);
        if (!supportedContainer) {
            throw new AudioInputRejectedException(
                    ErrorCode.AUDIO_FORMAT_NOT_SUPPORTED, "Audio container is not supported");
        }
        if (result.durationMs() > safetyProperties.getMaxDurationMs()) {
            throw new AudioInputRejectedException(
                    ErrorCode.AUDIO_DURATION_TOO_LONG, "Audio exceeds the maximum allowed duration");
        }
    }

    private byte[] readProcessOutput(Process process) {
        try (ExecutorService outputReader = Executors.newVirtualThreadPerTaskExecutor()) {
            Future<String> diagnostics = outputReader.submit(() -> {
                try (InputStream input = process.getErrorStream();
                        var captured = new java.io.ByteArrayOutputStream()) {
                    byte[] buffer = new byte[1024];
                    int count;
                    while ((count = input.read(buffer)) != -1) {
                        int remaining = 4096 - captured.size();
                        if (remaining > 0) captured.write(buffer, 0, Math.min(remaining, count));
                    }
                    return captured.toString(java.nio.charset.StandardCharsets.UTF_8);
                }
            });
            Future<byte[]> output = outputReader.submit(() -> {
                try {
                    return BoundedProcessOutput.read(
                            process.getInputStream(), safetyProperties.getMaxDecodedPcmBytes());
                } catch (RuntimeException | IOException exception) {
                    terminate(process);
                    throw exception;
                }
            });
            try {
                if (!process.waitFor(safetyProperties.getFfmpegTimeoutMs(), TimeUnit.MILLISECONDS)) {
                    terminate(process);
                    throw new AudioInputRejectedException(ErrorCode.AUDIO_DECODE_TIMEOUT, "Audio decoding timed out");
                }
            } catch (InterruptedException exception) {
                terminate(process);
                Thread.currentThread().interrupt();
                throw new AudioInputRejectedException(ErrorCode.AUDIO_DECODE_TIMEOUT, "Audio decoding was interrupted");
            }
            try {
                if (process.exitValue() != 0)
                    log.atWarn()
                            .addKeyValue("event", "audio.ffmpeg_failed")
                            .addKeyValue("exit_code", process.exitValue())
                            .addKeyValue("has_diagnostics", !diagnostics.get().isBlank())
                            .log("FFmpeg decode failed");
                return output.get();
            } catch (InterruptedException exception) {
                Thread.currentThread().interrupt();
                terminate(process);
                throw new AudioInputRejectedException(ErrorCode.AUDIO_DECODE_TIMEOUT, "Audio decoding was interrupted");
            } catch (ExecutionException exception) {
                Throwable cause = exception.getCause();
                if (cause instanceof RuntimeException runtimeException) {
                    throw runtimeException;
                }
                throw new IllegalStateException("Could not read FFmpeg output", cause);
            }
        }
    }

    private void terminate(Process process) {
        if (process.isAlive()) {
            process.destroy();
            if (process.isAlive()) {
                process.destroyForcibly();
            }
        }
    }

    private List<String> command(Path inputFile) {
        return List.of(
                ffmpegBinary,
                "-hide_banner",
                "-loglevel",
                "error",
                "-i",
                inputFile.toString(),
                "-f",
                CanonicalAudioFormat.FFMPEG_OUTPUT_FORMAT,
                "-acodec",
                CanonicalAudioFormat.FFMPEG_AUDIO_CODEC,
                "-ac",
                String.valueOf(CanonicalAudioFormat.CHANNEL_COUNT),
                "-ar",
                String.valueOf(CanonicalAudioFormat.SAMPLE_RATE),
                CanonicalAudioFormat.FFMPEG_OUTPUT_PIPE);
    }

    private void deleteInputFile(Path inputFile, String operation, PipelineTelemetry telemetry) {
        if (inputFile == null) {
            return;
        }
        try {
            Files.deleteIfExists(inputFile);
        } catch (IOException ignored) {
            telemetry.count("hashtune.cleanup.failures", operation + "_temp", "error");
            // Temporary-file cleanup must not hide the decoding result
        }
    }
}
