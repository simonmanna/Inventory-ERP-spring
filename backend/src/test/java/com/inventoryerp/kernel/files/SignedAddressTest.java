package com.inventoryerp.kernel.files;

import static org.assertj.core.api.Assertions.assertThat;

import java.time.Duration;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

/** The expiry of a signed file address: the same one within a quarter hour, so a browser keeps a till's pictures. */
class SignedAddressTest {

    static final long QUARTER = 15 * 60 * 1000;

    @Test
    @DisplayName("links signed within a quarter hour expire together, 45 to 60 minutes from now")
    void expiry() {
        long start = 1_700_000_100_000L - Math.floorMod(1_700_000_100_000L, QUARTER);
        assertThat(FilesService.signExpiry(start)).isEqualTo(start + 4 * QUARTER);
        assertThat(FilesService.signExpiry(start + QUARTER - 1)).isEqualTo(start + 4 * QUARTER);
        assertThat(FilesService.signExpiry(start + QUARTER)).isEqualTo(start + 5 * QUARTER);
        for (long at = start; at < start + QUARTER; at += 60_000) {
            assertThat(FilesService.signExpiry(at) - at).isBetween(3 * QUARTER, 4 * QUARTER);
        }
    }

    @Test
    @DisplayName("the download limit counts per file: a page of a hundred pictures does not use it up")
    void limitPerFile() throws NoSuchMethodException {
        var limit = FilesController.class.getMethod("download", String.class, String.class, String.class, String.class)
                .getAnnotation(com.inventoryerp.kernel.security.Throttle.class);
        assertThat(limit.perPathVariable()).isEqualTo("id");
        assertThat(limit.limit()).isEqualTo(100);
    }

    @Test
    @DisplayName("a browser may keep a picture until its address expires, not longer")
    void timeLeft() {
        long now = System.currentTimeMillis();
        assertThat(FilesService.timeLeft(String.valueOf(now + 600_000))).isBetween(Duration.ofSeconds(590),
                Duration.ofSeconds(600));
        assertThat(FilesService.timeLeft(String.valueOf(now - 1))).isEqualTo(Duration.ZERO);
        assertThat(FilesService.timeLeft("soon")).isEqualTo(Duration.ZERO);
        assertThat(FilesService.timeLeft(null)).isEqualTo(Duration.ZERO);
    }
}
