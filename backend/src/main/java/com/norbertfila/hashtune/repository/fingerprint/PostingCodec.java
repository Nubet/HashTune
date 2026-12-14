package com.norbertfila.hashtune.repository.fingerprint;

import com.google.protobuf.CodedInputStream;
import com.google.protobuf.CodedOutputStream;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.UncheckedIOException;
import java.util.ArrayList;
import java.util.List;

final class PostingCodec {
    private static final int FRAMES = 1;
    private static final int MILLIS = 2;
    private static final int SAMPLE_RATE = 22050;
    private static final long HOP_MILLIS = 512000L;

    record Posting(int track, int offset) {
        Posting {
            if (track <= 0 || offset < 0) throw new IllegalArgumentException("Invalid posting");
        }
    }

    private static int frame(int ms) {
        return (int) ((ms * (long) SAMPLE_RATE + HOP_MILLIS / 2) / HOP_MILLIS);
    }

    private static int millis(int frame) {
        return (int) ((frame * HOP_MILLIS + SAMPLE_RATE / 2) / SAMPLE_RATE);
    }

    private static boolean fitsFrame(Posting entry) {
        int frame = frame(entry.offset);
        return frame <= 65535 && millis(frame) == entry.offset;
    }

    static byte[] encode(List<Posting> entries) {
        boolean frames = entries.stream().allMatch(PostingCodec::fitsFrame);
        var bytes = new ByteArrayOutputStream();
        var out = CodedOutputStream.newInstance(bytes, 256);
        try {
            out.writeRawByte(frames ? FRAMES : MILLIS);
            out.writeUInt32NoTag(entries.size());
            int previous = 0;
            for (var entry : entries) {
                if (entry.track < previous) throw new IllegalArgumentException("Unsorted track IDs");
                out.writeUInt32NoTag(entry.track - previous);
                previous = entry.track;
                if (frames) {
                    int position = frame(entry.offset);
                    out.writeRawByte(position >>> 8);
                    out.writeRawByte(position);
                } else {
                    out.writeFixed32NoTag(entry.offset);
                }
            }
            out.flush();
            return bytes.toByteArray();
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        }
    }

    static List<Posting> decode(byte[] bytes) {
        if (bytes == null) return new ArrayList<>();
        var input = CodedInputStream.newInstance(bytes);
        try {
            int format = input.readRawByte();
            if (format != FRAMES && format != MILLIS) throw new IllegalArgumentException("Unknown posting format");
            int count = input.readUInt32();
            if (count < 0 || count > bytes.length / 3) throw new IllegalArgumentException("Invalid posting count");
            var result = new ArrayList<Posting>(count);
            int track = 0;
            for (int i = 0; i < count; i++) {
                long delta = input.readUInt64();
                if (delta < 0 || delta > Integer.MAX_VALUE - track)
                    throw new IllegalArgumentException("Invalid track delta");
                track += (int) delta;
                int offset = format == FRAMES
                        ? millis((input.readRawByte() & 255) << 8 | (input.readRawByte() & 255))
                        : input.readFixed32();
                result.add(new Posting(track, offset));
            }
            if (!input.isAtEnd()) throw new IllegalArgumentException("Trailing posting data");
            return result;
        } catch (IOException e) {
            throw new IllegalArgumentException("Truncated posting list", e);
        }
    }
}
