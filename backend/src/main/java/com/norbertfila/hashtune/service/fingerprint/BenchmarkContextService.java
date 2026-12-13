package com.norbertfila.hashtune.service.fingerprint;

import com.norbertfila.hashtune.configuration.AudioProperties;
import com.sun.management.OperatingSystemMXBean;
import java.lang.management.ManagementFactory;
import java.util.Map;
import java.util.TreeMap;
import lombok.RequiredArgsConstructor;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.boot.info.BuildProperties;
import org.springframework.core.env.Environment;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.core.RowCallbackHandler;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Isolation;
import org.springframework.transaction.annotation.Transactional;

@Service
@RequiredArgsConstructor
public class BenchmarkContextService {
    private final JdbcTemplate jdbc;
    private final FingerprintProfile profile;
    private final AudioProperties audio;
    private final ObjectProvider<BuildProperties> build;
    private final Environment environment;
    private String decoderVersion;

    @Transactional(readOnly = true, isolation = Isolation.REPEATABLE_READ)
    public Context snapshot() {
        Map<String, Long> profiles = new TreeMap<>();
        StringBuilder manifest = new StringBuilder();
        StringBuilder catalog = new StringBuilder();
        long[] totals = new long[2];
        jdbc.query("""
                SELECT t.id, t.checksum, t.status, m.profile_id, m.fingerprint_count, m.indexed_at
                FROM tracks t LEFT JOIN fingerprint_index_metadata m ON m.track_id = t.id
                WHERE t.status = 'INDEXED' OR m.track_id IS NOT NULL
                    OR EXISTS (SELECT 1 FROM audio_fingerprints f WHERE f.track_id = t.id)
                ORDER BY t.id
                """, (RowCallbackHandler) row -> {
            String id = row.getString("profile_id");
            profiles.merge(
                    !"INDEXED".equals(row.getString("status")) ? "unready" : id == null ? "unknown" : id,
                    1L,
                    Long::sum);
            totals[0]++;
            totals[1] += row.getLong("fingerprint_count");
            catalog.append(row.getString("id"))
                    .append('|')
                    .append(row.getString("checksum"))
                    .append('\n');
            manifest.append(row.getString("id"))
                    .append('|')
                    .append(row.getString("checksum"))
                    .append('|')
                    .append(id)
                    .append('|')
                    .append(row.getLong("fingerprint_count"))
                    .append('|')
                    .append(row.getTimestamp("indexed_at"))
                    .append('\n');
        });
        Long busy = jdbc.queryForObject(
                "SELECT COUNT(*) FROM indexing_jobs WHERE status IN ('PENDING', 'PROCESSING')", Long.class);
        BuildProperties properties = build.getIfAvailable();
        Map<String, Object> runtime = Map.of(
                "fingerprintStorage",
                environment.getProperty("app.fingerprints.mode", "postgres"),
                "java",
                System.getProperty("java.version"),
                "os",
                System.getProperty("os.name"),
                "architecture",
                System.getProperty("os.arch"),
                "processors",
                Runtime.getRuntime().availableProcessors(),
                "maxHeapBytes",
                Runtime.getRuntime().maxMemory(),
                "ffmpeg",
                decoderVersion());
        return new Context(
                properties == null ? "unknown" : properties.get("revision"),
                audio.getEngine(),
                profile.id(),
                profile.parameters(),
                profile.matching(),
                FingerprintProfile.digest(catalog.toString()),
                FingerprintProfile.digest(manifest.toString()),
                totals[0],
                totals[1],
                profiles,
                busy == null ? 0 : busy,
                runtime,
                environment.getProperty("app.telemetry.enabled", Boolean.class, true),
                resources());
    }

    private Map<String, Long> resources() {
        var operatingSystem = ManagementFactory.getOperatingSystemMXBean();
        long cpu = operatingSystem instanceof OperatingSystemMXBean extended ? extended.getProcessCpuTime() : -1;
        long gcMillis = ManagementFactory.getGarbageCollectorMXBeans().stream()
                .mapToLong(bean -> Math.max(0, bean.getCollectionTime()))
                .sum();
        return Map.of(
                "processCpuNanos",
                cpu,
                "heapUsedBytes",
                ManagementFactory.getMemoryMXBean().getHeapMemoryUsage().getUsed(),
                "gcMillis",
                gcMillis,
                "processStartedAt",
                ManagementFactory.getRuntimeMXBean().getStartTime());
    }

    private synchronized String decoderVersion() {
        if (decoderVersion != null) return decoderVersion;
        decoderVersion = "unknown";
        if (audio.getFfmpegBinary() == null) return decoderVersion;
        Process process = null;
        try {
            process = new ProcessBuilder(audio.getFfmpegBinary(), "-version")
                    .redirectErrorStream(true)
                    .start();
            if (process.waitFor(2, java.util.concurrent.TimeUnit.SECONDS) && process.exitValue() == 0) {
                try (var input = process.getInputStream()) {
                    decoderVersion = new String(input.readNBytes(4096), java.nio.charset.StandardCharsets.UTF_8)
                            .lines()
                            .findFirst()
                            .orElse("unknown");
                }
            }
        } catch (java.io.IOException ignored) {
            decoderVersion = "unavailable";
        } catch (InterruptedException interrupted) {
            Thread.currentThread().interrupt();
        } finally {
            if (process != null && process.isAlive()) process.destroyForcibly();
        }
        return decoderVersion;
    }

    public record Context(
            String revision,
            String engine,
            String profileId,
            Map<String, Object> fingerprinting,
            Map<String, Object> matching,
            String catalogId,
            String indexId,
            long indexedTracks,
            long fingerprintRows,
            Map<String, Long> indexProfiles,
            long busyJobs,
            Map<String, Object> runtime,
            boolean telemetryEnabled,
            Map<String, Long> resources) {}
}
