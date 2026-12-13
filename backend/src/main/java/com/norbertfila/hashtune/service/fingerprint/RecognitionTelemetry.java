package com.norbertfila.hashtune.service.fingerprint;

import com.norbertfila.hashtune.repository.fingerprint.FingerprintRepository.FingerprintMatch;
import com.norbertfila.hashtune.telemetry.PipelineTelemetry;
import lombok.extern.slf4j.Slf4j;

@Slf4j
final class RecognitionTelemetry {
    private RecognitionTelemetry() {}

    static void recordDecision(
            PipelineTelemetry telemetry,
            FingerprintMatcher.Decision decision,
            java.util.List<FingerprintMatch> matches,
            int hashes,
            SpectralFingerprinting.Analysis analysis,
            long duration,
            String profile) {
        if (telemetry == PipelineTelemetry.NOOP) return;
        int rows = matches.size();
        String length =
                duration < 3000 ? "under_3s" : duration < 6000 ? "3_6s" : duration < 10000 ? "6_10s" : "10s_plus";
        telemetry.count(
                "hashtune.recognition.samples", length, decision.match().trackId() == null ? "no_match" : "matched");
        boolean benchmark = "benchmark".equals(org.slf4j.MDC.get("traffic"));
        if (benchmark || log.isDebugEnabled()) {
            var event = benchmark ? log.atInfo() : log.atDebug();
            event.addKeyValue("event", "recognition.candidates")
                    .addKeyValue(
                            "candidates",
                            decision.topCandidates().stream()
                                    .map(c -> java.util.Map.of(
                                            "track_id",
                                            c.trackId().toString(),
                                            "confidence",
                                            c.confidence(),
                                            "significance",
                                            c.significance(),
                                            "offset_cluster_size",
                                            c.offsetClusterSize()))
                                    .toList())
                    .log("Top candidates by significance");
        }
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
                .addKeyValue("outcome", decision.match().trackId() == null ? "no_match" : "matched")
                .addKeyValue("sample_duration_ms", duration)
                .addKeyValue("peak_count", analysis.peaks())
                .addKeyValue("fingerprint_count", analysis.fingerprints().size())
                .addKeyValue("distinct_hash_count", hashes)
                .addKeyValue(
                        "matched_hash_count",
                        matches.stream().map(FingerprintMatch::hash).distinct().count())
                .addKeyValue("db_rows_fetched", rows)
                .addKeyValue("best_candidate_track_id", decision.bestCandidate().trackId())
                .addKeyValue("required_confidence", FingerprintMatcher.MINIMUM_CONFIDENCE)
                .addKeyValue("required_significance", FingerprintMatcher.MINIMUM_SIGNIFICANCE)
                .addKeyValue("required_cluster_size", FingerprintMatcher.MINIMUM_OFFSET_CLUSTER_SIZE)
                .addKeyValue("algorithm_version", FingerprintProfile.ALGORITHM_VERSION)
                .addKeyValue("fingerprint_profile", profile)
                .addKeyValue("candidate_count", decision.candidateCount())
                .addKeyValue("confidence", decision.bestCandidate().confidence())
                .addKeyValue("offset_cluster_size", decision.bestCandidate().offsetClusterSize())
                .addKeyValue("significance", decision.bestCandidate().significance())
                .addKeyValue("matched", decision.match().trackId() != null)
                .log("Recognition decision");
    }
}
