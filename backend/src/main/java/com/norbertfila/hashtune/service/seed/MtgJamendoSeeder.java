package com.norbertfila.hashtune.service.seed;

import com.norbertfila.hashtune.configuration.MtgJamendoSeedProperties;
import com.norbertfila.hashtune.configuration.StorageProperties;
import com.norbertfila.hashtune.entity.indexing.IndexingJob;
import com.norbertfila.hashtune.entity.indexing.IndexingJobStatus;
import com.norbertfila.hashtune.entity.track.Track;
import com.norbertfila.hashtune.entity.track.TrackOrigin;
import com.norbertfila.hashtune.entity.track.TrackStatus;
import com.norbertfila.hashtune.repository.fingerprint.FingerprintRepository;
import com.norbertfila.hashtune.repository.indexing.IndexingJobRepository;
import com.norbertfila.hashtune.repository.track.TrackRepository;
import com.norbertfila.hashtune.service.metadata.CoverArtProvider;
import com.norbertfila.hashtune.service.storage.ObjectStoragePort;
import com.norbertfila.hashtune.telemetry.PipelineStage;
import com.norbertfila.hashtune.telemetry.PipelineTelemetry;
import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.MessageDigest;
import java.time.Instant;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.boot.ApplicationArguments;
import org.springframework.boot.ApplicationRunner;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.stereotype.Component;

@Slf4j
@Component
@RequiredArgsConstructor
@ConditionalOnProperty(name = "app.seed.mtg-jamendo.enabled", havingValue = "true")
public class MtgJamendoSeeder implements ApplicationRunner {
    private static final String MANIFEST = "metadata.csv";

    private final MtgJamendoSeedProperties properties;
    private final ObjectStoragePort storage;
    private final StorageProperties storageProperties;
    private final TrackRepository tracks;
    private final IndexingJobRepository jobs;
    private final CoverArtProvider coverArtProvider;
    private final FingerprintRepository fingerprints;
    private final PipelineTelemetry telemetry;

    @Override
    public void run(ApplicationArguments args) throws IOException {
        Path directory = Path.of(properties.getDirectory()).toAbsolutePath().normalize();
        Path manifest = directory.resolve(MANIFEST);
        if (!Files.isRegularFile(manifest)) {
            log.warn("Skipping MTG-Jamendo seed; manifest not found at {}", manifest);
            return;
        }
        List<Map<String, String>> rows = parseCsv(Files.readString(manifest));
        int imported = 0;
        int skipped = 0;

        for (Map<String, String> row : rows) {
            Path audio = resolveAudio(directory, required(row, "audio_path"));
            String result = telemetry.ingestion(
                    "seed",
                    Files.size(audio),
                    () -> {
                        try {
                            return importRow(row, audio);
                        } catch (IOException failure) {
                            throw new java.io.UncheckedIOException(failure);
                        }
                    },
                    value -> value);
            if (result.equals("accepted")) imported++;
            else skipped++;
        }

        log.info("MTG-Jamendo seed complete: imported={}, skipped={}", imported, skipped);
    }

    private String importRow(Map<String, String> row, Path audio) throws IOException {
        String checksum = telemetry.measure("seed", PipelineStage.CHECKSUM, () -> sha256(audio));
        Optional<Track> existing = tracks.findByChecksum(checksum);
        if (existing.isPresent()) {
            Track existingTrack = markAsMtgJamendo(existing.get());
            refreshCoverArt(existingTrack);
            if (!jobs.existsByTrackId(existingTrack.id())) {
                Instant now = Instant.now();
                jobs.save(new IndexingJob(
                        UUID.randomUUID(),
                        existingTrack.id(),
                        IndexingJobStatus.PENDING,
                        0,
                        0,
                        null,
                        null,
                        now,
                        null,
                        null));
            }
            return "duplicate";
        }

        UUID id = UUID.nameUUIDFromBytes(("mtg-jamendo:" + required(row, "track_id")).getBytes(StandardCharsets.UTF_8));
        String objectKey = "audio/" + id + "/original-" + audio.getFileName();
        try (InputStream input = Files.newInputStream(audio)) {
            storage.put(storageProperties.getAudioBucket(), objectKey, input, Files.size(audio), "audio/mpeg");
        }

        Instant now = Instant.now();
        Track track = tracks.save(new Track(
                id,
                required(row, "title"),
                required(row, "artist"),
                required(row, "album"),
                TrackOrigin.MTG_JAMENDO,
                null,
                Math.round(Double.parseDouble(required(row, "duration_seconds")) * 1000),
                objectKey,
                checksum,
                TrackStatus.UPLOADED,
                now,
                now));
        track = refreshCoverArt(track);
        jobs.save(new IndexingJob(
                UUID.randomUUID(), track.id(), IndexingJobStatus.PENDING, 0, 0, null, null, now, null, null));
        return "accepted";
    }

    private Track refreshCoverArt(Track track) {
        if (track.coverArtUrl() != null) {
            return track;
        }
        return coverArtProvider
                .findCoverArt(track.title(), track.artist(), track.album())
                .map(url -> tracks.save(new Track(
                        track.id(),
                        track.title(),
                        track.artist(),
                        track.album(),
                        track.origin(),
                        track.albumArtist(),
                        track.composer(),
                        track.genre(),
                        track.releaseYear(),
                        track.trackNumber(),
                        track.discNumber(),
                        track.isrc(),
                        track.barcode(),
                        track.comment(),
                        url,
                        track.coverArtObjectKey(),
                        track.coverArtMimeType(),
                        track.durationMs(),
                        track.audioObjectKey(),
                        track.checksum(),
                        track.status(),
                        track.createdAt(),
                        Instant.now())))
                .orElse(track);
    }

    private Track markAsMtgJamendo(Track track) {
        if (track.origin() == TrackOrigin.MTG_JAMENDO) {
            return track;
        }
        return tracks.save(new Track(
                track.id(),
                track.title(),
                track.artist(),
                track.album(),
                TrackOrigin.MTG_JAMENDO,
                track.albumArtist(),
                track.composer(),
                track.genre(),
                track.releaseYear(),
                track.trackNumber(),
                track.discNumber(),
                track.isrc(),
                track.barcode(),
                track.comment(),
                track.coverArtUrl(),
                track.coverArtObjectKey(),
                track.coverArtMimeType(),
                track.durationMs(),
                track.audioObjectKey(),
                track.checksum(),
                track.status(),
                track.createdAt(),
                Instant.now()));
    }

    static List<Map<String, String>> parseCsv(String input) {
        List<List<String>> records = new ArrayList<>();
        List<String> record = new ArrayList<>();
        StringBuilder field = new StringBuilder();
        boolean quoted = false;

        for (int index = 0; index < input.length(); index++) {
            char character = input.charAt(index);
            if (character == '"') {
                if (quoted && index + 1 < input.length() && input.charAt(index + 1) == '"') {
                    field.append('"');
                    index++;
                } else {
                    quoted = !quoted;
                }
            } else if (character == ',' && !quoted) {
                record.add(field.toString());
                field.setLength(0);
            } else if (character == '\n' && !quoted) {
                record.add(field.toString().replaceFirst("\\r$", ""));
                field.setLength(0);
                if (record.stream().anyMatch(value -> !value.isBlank())) {
                    records.add(record);
                }
                record = new ArrayList<>();
            } else {
                field.append(character);
            }
        }

        if (field.length() > 0 || !record.isEmpty()) {
            record.add(field.toString().replaceFirst("\\r$", ""));
            records.add(record);
        }
        if (records.isEmpty()) {
            return List.of();
        }

        List<String> headers = records.getFirst();
        headers.set(0, headers.getFirst().replace("\uFEFF", ""));
        return records.subList(1, records.size()).stream()
                .map(values -> {
                    if (values.size() != headers.size()) {
                        throw new IllegalArgumentException("Invalid MTG-Jamendo metadata row");
                    }
                    Map<String, String> row = new HashMap<>();
                    for (int index = 0; index < headers.size(); index++) {
                        row.put(headers.get(index), values.get(index));
                    }
                    return row;
                })
                .toList();
    }

    private Path resolveAudio(Path directory, String relativePath) {
        Path audio = directory.resolve(relativePath).normalize();
        if (!audio.startsWith(directory) || !Files.isRegularFile(audio)) {
            throw new IllegalArgumentException("MTG-Jamendo audio file not found: " + relativePath);
        }
        return audio;
    }

    private String sha256(Path path) throws IOException {
        try (InputStream input = Files.newInputStream(path)) {
            MessageDigest digest = MessageDigest.getInstance("SHA-256");
            input.transferTo(new java.security.DigestOutputStream(java.io.OutputStream.nullOutputStream(), digest));
            return java.util.HexFormat.of().formatHex(digest.digest());
        } catch (java.security.NoSuchAlgorithmException exception) {
            throw new IllegalStateException("SHA-256 is unavailable", exception);
        }
    }

    private String required(Map<String, String> row, String field) {
        String value = row.get(field);
        if (value == null || value.isBlank()) {
            throw new IllegalArgumentException("Missing MTG-Jamendo metadata field: " + field);
        }
        return value;
    }
}
