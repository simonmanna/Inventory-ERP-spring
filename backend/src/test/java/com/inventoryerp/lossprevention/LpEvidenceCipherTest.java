package com.inventoryerp.lossprevention;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.inventoryerp.lossprevention.application.LpEvidenceCipher;
import com.inventoryerp.lossprevention.application.LpEvidenceCipher.IntegrityException;
import java.nio.charset.StandardCharsets;
import java.util.Arrays;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

/** Evidence at rest: encrypted, bound to its record, and refused when altered. */
class LpEvidenceCipherTest {

    final LpEvidenceCipher cipher = new LpEvidenceCipher("evidence-test-key", "", "jwt-secret");
    final byte[] clip = "not really a video, but bytes all the same".getBytes(StandardCharsets.UTF_8);

    @Test
    @DisplayName("a stored clip decrypts to the same bytes and never holds them in the clear")
    void roundTrip() throws Exception {
        byte[] stored = cipher.encrypt("ev-1", clip);
        assertThat(Arrays.copyOfRange(stored, 0, 4)).isEqualTo("LPE1".getBytes(StandardCharsets.US_ASCII));
        assertThat(new String(stored, StandardCharsets.ISO_8859_1)).doesNotContain("bytes all the same");
        assertThat(cipher.decrypt("ev-1", stored)).isEqualTo(clip);
        // A fresh IV each time: the same clip stored twice differs.
        assertThat(cipher.encrypt("ev-1", clip)).isNotEqualTo(stored);
    }

    @Test
    @DisplayName("a stored clip moved to another record, altered, or not in the format is refused")
    void refused() {
        byte[] stored = cipher.encrypt("ev-1", clip);
        assertThatThrownBy(() -> cipher.decrypt("ev-2", stored)).isInstanceOf(IntegrityException.class);
        byte[] altered = stored.clone();
        altered[altered.length - 20] ^= 0x01;
        assertThatThrownBy(() -> cipher.decrypt("ev-1", altered)).isInstanceOf(IntegrityException.class);
        assertThatThrownBy(() -> cipher.decrypt("ev-1", "garbage".getBytes(StandardCharsets.UTF_8)))
                .isInstanceOf(IntegrityException.class);
        LpEvidenceCipher other = new LpEvidenceCipher("another-key", "", "jwt-secret");
        assertThatThrownBy(() -> other.decrypt("ev-1", stored)).isInstanceOf(IntegrityException.class);
    }

    @Test
    @DisplayName("the key: LP_EVIDENCE_KEY, else ENCRYPTION_KEY, else the JWT secret; none refuses to start")
    void keyChoice() {
        String jwtOnly = new LpEvidenceCipher("", "", "jwt-secret").keyId();
        assertThat(new LpEvidenceCipher("", "", "jwt-secret").keyId()).isEqualTo(jwtOnly);
        assertThat(new LpEvidenceCipher("", "enc-key", "jwt-secret").keyId()).isNotEqualTo(jwtOnly)
                .isEqualTo(new LpEvidenceCipher("", "enc-key", "other").keyId());
        assertThat(cipher.keyId()).hasSize(16).isNotEqualTo(jwtOnly);
        assertThatThrownBy(() -> new LpEvidenceCipher("", "", "")).isInstanceOf(IllegalStateException.class);
    }

    @Test
    @DisplayName("sha256 is lowercase hex")
    void sha256() {
        assertThat(LpEvidenceCipher.sha256("abc".getBytes(StandardCharsets.UTF_8)))
                .isEqualTo("ba7816bf8f01cfea414140de5dae2223b00361a396177a9cb410ff61f20015ad");
    }

    @Test
    @DisplayName("LPE2: chunked, ranges decrypt alone, and a moved, reordered, dropped or altered chunk is refused")
    void chunked() throws Exception {
        byte[] video = new byte[10_000];
        new java.util.Random(7).nextBytes(video);
        LpEvidenceCipher c = cipher;
        java.lang.reflect.Method m = LpEvidenceCipher.class.getDeclaredMethod("encryptChunked", String.class,
                byte[].class, int.class);
        m.setAccessible(true);
        byte[] stored = (byte[]) m.invoke(c, "ev-9", video, 1024);
        assertThat(Arrays.copyOfRange(stored, 0, 4)).isEqualTo("LPE2".getBytes(StandardCharsets.US_ASCII));
        assertThat(c.decrypt("ev-9", stored)).isEqualTo(video);
        assertThat(c.plainLength(stored)).isEqualTo(10_000);
        assertThat(c.decryptRange("ev-9", stored, 1000, 3100)).isEqualTo(Arrays.copyOfRange(video, 1000, 3101));
        assertThat(c.decryptRange("ev-9", stored, 9990, 9999)).isEqualTo(Arrays.copyOfRange(video, 9990, 10_000));
        assertThatThrownBy(() -> c.decrypt("ev-8", stored)).isInstanceOf(IntegrityException.class);
        // Swap chunks 1 and 2 (same length): the index in the associated data refuses them.
        int per = 12 + 1024 + 16;
        int head = 52;
        byte[] swapped = stored.clone();
        System.arraycopy(stored, head + per, swapped, head + 2 * per, per);
        System.arraycopy(stored, head + 2 * per, swapped, head + per, per);
        assertThatThrownBy(() -> c.decrypt("ev-9", swapped)).isInstanceOf(IntegrityException.class);
        assertThatThrownBy(() -> c.decryptRange("ev-9", swapped, 1100, 1200)).isInstanceOf(IntegrityException.class);
        // Truncated by the last chunk, or the header's length changed to match: refused.
        byte[] cut = Arrays.copyOf(stored, stored.length - (12 + 10_000 % 1024 + 16));
        assertThatThrownBy(() -> c.decrypt("ev-9", cut)).isInstanceOf(IntegrityException.class);
        byte[] header = stored.clone();
        header[13] ^= 0x01;
        assertThatThrownBy(() -> c.decrypt("ev-9", header)).isInstanceOf(IntegrityException.class);
        byte[] flipped = stored.clone();
        flipped[head + per + 20] ^= 0x01;
        assertThatThrownBy(() -> c.decryptRange("ev-9", flipped, 1024, 1030)).isInstanceOf(IntegrityException.class);
        // Old LPE1 clips still read, whole or by range.
        byte[] old = c.encrypt("ev-1", clip);
        assertThat(c.decrypt("ev-1", old)).isEqualTo(clip);
        assertThat(c.decryptRange("ev-1", old, 4, 9)).isEqualTo(Arrays.copyOfRange(clip, 4, 10));
        assertThat(c.plainLength(old)).isEqualTo(clip.length);
        // An empty clip is one empty chunk.
        assertThat(c.decrypt("ev-0", c.encryptChunked("ev-0", new byte[0]))).isEmpty();
    }
}
