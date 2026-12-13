package com.norbertfila.hashtune.service.metadata;

import com.drew.imaging.FileTypeDetector;
import com.drew.imaging.ImageMetadataReader;
import com.drew.imaging.ImageProcessingException;
import com.drew.imaging.mp3.Mp3MetadataReader;
import com.drew.metadata.Metadata;
import com.norbertfila.hashtune.configuration.AudioSafetyProperties;
import com.norbertfila.hashtune.exceptions.ErrorCode;
import com.norbertfila.hashtune.exceptions.audio.AudioInputRejectedException;
import com.norbertfila.hashtune.service.audio.AudioInput;
import com.norbertfila.hashtune.telemetry.PipelineStage;
import com.norbertfila.hashtune.telemetry.PipelineTelemetry;
import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.io.InputStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Locale;
import java.util.stream.StreamSupport;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.jaudiotagger.audio.AudioFile;
import org.jaudiotagger.audio.AudioFileIO;
import org.jaudiotagger.audio.exceptions.CannotReadException;
import org.jaudiotagger.audio.exceptions.InvalidAudioFrameException;
import org.jaudiotagger.audio.exceptions.ReadOnlyFileException;
import org.jaudiotagger.tag.FieldKey;
import org.jaudiotagger.tag.Tag;
import org.jaudiotagger.tag.TagException;
import org.jaudiotagger.tag.datatype.Artwork;
import org.springframework.stereotype.Component;

@Component
@RequiredArgsConstructor
@Slf4j
public class AudioMetadataReader {
    private final AudioSafetyProperties safetyProperties;
    private final PipelineTelemetry telemetry;

    public AudioMetadata read(AudioInput file) {
        AudioMetadata metadata = telemetry.measure("ingestion", PipelineStage.METADATA, () -> readMetadata(file));
        telemetry.count(
                "hashtune.metadata.results",
                "read",
                metadata.title() == null && metadata.artist() == null ? "empty" : "present");
        return metadata;
    }

    private AudioMetadata readMetadata(AudioInput file) {
        if (isFlac(file)) {
            return readFlac(file);
        }
        if (isM4a(file)) {
            return readM4a(file);
        }
        try (InputStream input = file.open()) {
            Metadata metadata =
                    isMp3(file) ? Mp3MetadataReader.readMetadata(input) : ImageMetadataReader.readMetadata(input);
            return AudioMetadata.basic(value(metadata, "title"), value(metadata, "artist"), value(metadata, "album"));
        } catch (IOException | ImageProcessingException exception) {
            telemetry.count("hashtune.metadata.errors", "read", "fallback");
            log.debug("Could not read optional audio metadata from {}", file.originalFilename(), exception);
            return AudioMetadata.empty();
        }
    }

    private AudioMetadata readFlac(AudioInput file) {
        return readTaggedAudio(file, ".flac");
    }

    private AudioMetadata readM4a(AudioInput file) {
        return readTaggedAudio(file, ".m4a");
    }

    private AudioMetadata readTaggedAudio(AudioInput file, String fallbackExtension) {
        Path temporaryFile = null;
        try {
            String name = file.originalFilename();
            String extension = name != null && name.lastIndexOf('.') >= 0
                    ? name.substring(name.lastIndexOf('.'))
                    : fallbackExtension;
            temporaryFile = Files.createTempFile("hashtune-", extension);
            try (InputStream input = file.open()) {
                Files.copy(input, temporaryFile, java.nio.file.StandardCopyOption.REPLACE_EXISTING);
            }
            AudioFile audioFile = AudioFileIO.read(temporaryFile.toFile());
            Tag tag = audioFile.getTag();
            if (tag == null) {
                return AudioMetadata.empty();
            }
            Artwork artwork = tag.getFirstArtwork();
            EmbeddedArtwork embeddedArtwork = artwork == null ? null : readArtwork(artwork);
            return new AudioMetadata(
                    first(tag, FieldKey.TITLE),
                    first(tag, FieldKey.ARTIST),
                    first(tag, FieldKey.ALBUM),
                    first(tag, FieldKey.ALBUM_ARTIST),
                    first(tag, FieldKey.COMPOSER),
                    first(tag, FieldKey.GENRE),
                    first(tag, FieldKey.YEAR),
                    number(first(tag, FieldKey.TRACK)),
                    number(first(tag, FieldKey.DISC_NO)),
                    first(tag, FieldKey.ISRC),
                    first(tag, "BARCODE"),
                    first(tag, FieldKey.COMMENT),
                    embeddedArtwork);
        } catch (IOException
                | CannotReadException
                | InvalidAudioFrameException
                | ReadOnlyFileException
                | TagException exception) {
            telemetry.count("hashtune.metadata.errors", "read", "fallback");
            log.debug("Could not read optional audio metadata from {}", file.originalFilename(), exception);
            return AudioMetadata.empty();
        } finally {
            if (temporaryFile != null) {
                try {
                    Files.deleteIfExists(temporaryFile);
                } catch (IOException exception) {
                    telemetry.count("hashtune.cleanup.failures", "metadata_temp", "error");
                    // Temporary file cleanup is best effort.
                    log.debug("Could not delete temporary metadata file {}", temporaryFile, exception);
                }
            }
        }
    }

    private EmbeddedArtwork readArtwork(Artwork artwork) {
        String mimeType = artwork.getMimeType() == null
                ? ""
                : artwork.getMimeType().split(";", 2)[0].trim().toLowerCase(Locale.ROOT);
        if (!safetyProperties.getAllowedCoverArtContentTypes().contains(mimeType)) {
            throw new AudioInputRejectedException(
                    ErrorCode.AUDIO_COVER_ART_FORMAT_NOT_SUPPORTED, "Embedded cover art format is not supported");
        }
        byte[] data = artwork.getBinaryData();
        if (data.length > safetyProperties.getMaxCoverArtBytes()) {
            throw new AudioInputRejectedException(
                    ErrorCode.AUDIO_COVER_ART_TOO_LARGE, "Embedded cover art exceeds the maximum allowed size");
        }
        String detectedMime;
        try (InputStream input = new ByteArrayInputStream(data)) {
            detectedMime = FileTypeDetector.detectFileType(input).getMimeType();
        } catch (IOException exception) {
            throw new AudioInputRejectedException(
                    ErrorCode.AUDIO_COVER_ART_FORMAT_NOT_SUPPORTED, "Embedded cover art could not be inspected");
        }
        if (!mimeType.equalsIgnoreCase(detectedMime)) {
            throw new AudioInputRejectedException(
                    ErrorCode.AUDIO_COVER_ART_FORMAT_NOT_SUPPORTED, "Embedded cover art signature is invalid");
        }
        return new EmbeddedArtwork(data, mimeType);
    }

    private boolean isMp3(AudioInput file) {
        String name = file.originalFilename();
        return name != null && name.toLowerCase(Locale.ROOT).endsWith(".mp3");
    }

    private boolean isFlac(AudioInput file) {
        String name = file.originalFilename();
        return (name != null && name.toLowerCase(Locale.ROOT).endsWith(".flac"))
                || "audio/flac".equalsIgnoreCase(file.contentType());
    }

    private boolean isM4a(AudioInput file) {
        String name = file.originalFilename();
        if (name == null) {
            return false;
        }
        String lowerName = name.toLowerCase(Locale.ROOT);
        return lowerName.endsWith(".m4a") || lowerName.endsWith(".mp4");
    }

    private String first(Tag tag, FieldKey field) {
        return clean(tag.getFirst(field));
    }

    private String first(Tag tag, String field) {
        return clean(tag.getFirst(field));
    }

    private String clean(String value) {
        return value == null || value.isBlank() ? null : value.trim();
    }

    private Integer number(String value) {
        if (value == null) {
            return null;
        }
        try {
            return Integer.valueOf(value.split("/", 2)[0].trim());
        } catch (NumberFormatException ignored) {
            return null;
        }
    }

    private String value(Metadata metadata, String field) {
        return StreamSupport.stream(metadata.getDirectories().spliterator(), false)
                .flatMap(directory -> directory.getTags().stream())
                .filter(tag -> tag.getTagName().toLowerCase(Locale.ROOT).equals(field))
                .map(tag -> tag.getDescription())
                .filter(value -> value != null && !value.isBlank())
                .findFirst()
                .orElse(null);
    }

    public record AudioMetadata(
            String title,
            String artist,
            String album,
            String albumArtist,
            String composer,
            String genre,
            String releaseYear,
            Integer trackNumber,
            Integer discNumber,
            String isrc,
            String barcode,
            String comment,
            EmbeddedArtwork artwork) {
        static AudioMetadata basic(String title, String artist, String album) {
            return new AudioMetadata(title, artist, album, null, null, null, null, null, null, null, null, null, null);
        }

        static AudioMetadata empty() {
            return basic(null, null, null);
        }
    }

    public record EmbeddedArtwork(byte[] data, String mimeType) {}
}
