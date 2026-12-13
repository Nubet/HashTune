package com.norbertfila.hashtune.telemetry;

import com.norbertfila.hashtune.exceptions.application.ApplicationException;
import com.norbertfila.hashtune.exceptions.audio.AudioInputRejectedException;
import com.norbertfila.hashtune.exceptions.storage.StorageException;
import org.springframework.dao.DataAccessException;

public final class TelemetryErrorClassifier {
    private TelemetryErrorClassifier() {}

    public static String errorCode(Throwable failure) {
        for (Throwable cause = failure; cause != null; cause = cause.getCause()) {
            if (cause instanceof AudioInputRejectedException rejected) return rejected.code();
            if (cause instanceof ApplicationException application) return application.code();
            if (cause instanceof StorageException) return "STORAGE_UNAVAILABLE";
            if (cause instanceof DataAccessException) return "DATABASE_ERROR";
        }
        return "INTERNAL_ERROR";
    }
}
