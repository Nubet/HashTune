package com.norbertfila.hashtune.telemetry;

public enum PipelineStage {
    AUDIO_SPOOL,
    AUDIO_VALIDATION,
    CHECKSUM,
    COVER_LOOKUP,
    DECODE,
    DEDUPLICATION,
    DELETE,
    ENCODING,
    FFMPEG,
    FFT,
    FINGERPRINT_DELETE,
    FINGERPRINT_INSERT,
    FINGERPRINT_WRITE,
    JOB_SAVE,
    LOOKUP,
    MATCHING,
    METADATA,
    OPEN,
    PCM,
    PEAKS,
    PREPROCESSING,
    PROBE,
    PUT,
    TRACK_SAVE,
    VALIDATION
}
