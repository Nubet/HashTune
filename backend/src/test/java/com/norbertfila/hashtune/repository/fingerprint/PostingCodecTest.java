package com.norbertfila.hashtune.repository.fingerprint;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.norbertfila.hashtune.repository.fingerprint.PostingCodec.Posting;
import java.util.List;
import org.junit.jupiter.api.Test;

class PostingCodecTest {
    @Test
    void preservesAllFramePositionsAndFallsBackForLongOrOffGridAudio() {
        for (int i = 0; i <= 65536; i++) {
            int ms = (int) Math.round(i * 512000.0 / 22050);
            var entries = List.of(
                    new Posting(127, ms),
                    new Posting(127, ms),
                    new Posting(255, ms),
                    new Posting(Integer.MAX_VALUE, ms));
            byte[] data = PostingCodec.encode(entries);
            assertThat(data[0]).isEqualTo((byte) (i == 65536 ? 2 : 1));
            assertThat(PostingCodec.decode(data)).isEqualTo(entries);
        }
        var entries = List.of(new Posting(1, 1), new Posting(2, Integer.MAX_VALUE));
        assertThat(PostingCodec.decode(PostingCodec.encode(entries))).isEqualTo(entries);
    }

    @Test
    void rejectsInvalidLists() {
        for (byte[] bytes :
                List.of(new byte[] {3, 0}, new byte[] {1, 1, 1, 0}, new byte[] {1, 0, 1}, new byte[] {1, 1, 0, 0, 0})) {
            assertThatThrownBy(() -> PostingCodec.decode(bytes)).isInstanceOf(IllegalArgumentException.class);
        }
    }
}
