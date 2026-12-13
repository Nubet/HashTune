package com.norbertfila.hashtune.service.fingerprint;

import com.norbertfila.hashtune.telemetry.PipelineTelemetry;
import lombok.extern.slf4j.Slf4j;

@Slf4j
final class RecognitionTelemetry {
    private RecognitionTelemetry() {}

    static void recordDecision(
            PipelineTelemetry telemetry, FingerprintMatcher.Decision decision, int rows, int hashes) {
        telemetry.count("hashtune.recognition.decisions", "recognize", decision.reason());
        telemetry.amount("hashtune.recognition.lookup.rows", "recognize", rows);
        telemetry.amount("hashtune.recognition.distinct.hashes", "recognize", hashes);
        telemetry.amount("hashtune.recognition.candidates", "recognize", decision.candidateCount());
        telemetry.amount(
                "hashtune.recognition.confidence",
                "recognize",
                decision.bestCandidate().confidence());
        log.atInfo()
                .addKeyValue("event", "recognition.decision")
                .addKeyValue("reason", decision.reason())
                .addKeyValue("candidate_count", decision.candidateCount())
                .addKeyValue("confidence", decision.bestCandidate().confidence())
                .addKeyValue("offset_cluster_size", decision.bestCandidate().offsetClusterSize())
                .addKeyValue("significance", decision.bestCandidate().significance())
                .addKeyValue("matched", decision.match().trackId() != null)
                .log("Recognition decision");
    }
}
