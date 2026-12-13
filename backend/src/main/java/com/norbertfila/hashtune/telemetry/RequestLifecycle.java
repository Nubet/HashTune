package com.norbertfila.hashtune.telemetry;

import java.util.Map;
import lombok.extern.slf4j.Slf4j;
import org.slf4j.MDC;

@Slf4j
record RequestLifecycle(String domain, String operation, long start, Map<String, String> context) {
    static RequestLifecycle begin(String domain, String operation, long bytes) {
        var request = new RequestLifecycle(domain, operation, System.nanoTime(), MDC.getCopyOfContextMap());
        log.atInfo()
                .addKeyValue("event", domain + ".started")
                .addKeyValue("operation", operation)
                .addKeyValue("bytes", bytes)
                .log("Request started");
        return request;
    }

    void finish(String outcome, String code) {
        String suffix =
                switch (outcome) {
                    case "error" -> "failed";
                    case "duplicate", "rejected", "skipped" -> outcome;
                    default -> "completed";
                };
        var event = outcome.equals("error") ? log.atError() : log.atInfo();
        if (context != null)
            context.forEach((key, value) -> {
                if (MDC.get(key) == null) event.addKeyValue(key, value);
            });
        event.addKeyValue("event", domain + "." + suffix)
                .addKeyValue("operation", operation)
                .addKeyValue("outcome", outcome)
                .addKeyValue("error_code", code)
                .addKeyValue("duration_ms", (System.nanoTime() - start) / 1e6)
                .log("Request finished");
    }
}
