package com.inventoryerp.lossprevention.application;

import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.security.GeneralSecurityException;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.security.SecureRandom;
import java.util.Arrays;
import java.util.HexFormat;
import javax.crypto.Cipher;
import javax.crypto.spec.GCMParameterSpec;
import javax.crypto.spec.SecretKeySpec;
import org.bouncycastle.crypto.generators.SCrypt;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;

/**
 * Encrypts evidence clips before they reach the file storage (ADR-S077 §8): AES-256-GCM with a key derived by scrypt
 * from {@code LP_EVIDENCE_KEY}, else {@code ENCRYPTION_KEY}, else the JWT access secret. A stored clip is
 * {@code "LPE1" + 12-byte IV + ciphertext + 16-byte tag}; the evidence id is authenticated with it, so a file moved to
 * another record does not decrypt.
 *
 * <p>AI-3 (ADR-S102): new clips are stored as {@code LPE2}, in chunks of {@value #CHUNK} bytes so a byte range decrypts
 * only the chunks it covers. Header: {@code "LPE2" + chunk size (int) + chunk count (int) + plain length (long) +
 * SHA-256 of the plain clip (32)}; then per chunk {@code random 12-byte IV + ciphertext + 16-byte tag}. Every chunk's
 * associated data is the evidence id, the whole header, the chunk index and a last-chunk flag, so a chunk moved,
 * reordered, dropped, or a header altered fails authentication, and a full read also checks the SHA-256. {@code LPE1}
 * clips stay readable.
 *
 * <p>Changing the key makes clips stored under the old one unreadable; {@link #keyId()} is stored with each clip so the
 * screen can say so instead of reporting tampering.
 */
@Component
public class LpEvidenceCipher {

    public static final String FORMAT = "aes-256-gcm/LPE1";
    private static final byte[] MAGIC = "LPE1".getBytes(StandardCharsets.US_ASCII);
    /** AI-3: the chunked format; written for every new clip. */
    public static final String FORMAT_V2 = "aes-256-gcm/LPE2";
    private static final byte[] MAGIC2 = "LPE2".getBytes(StandardCharsets.US_ASCII);
    /** Plain bytes per chunk (256 KiB). */
    public static final int CHUNK = 256 * 1024;
    private static final int HEADER2 = 4 + 4 + 4 + 8 + 32;
    private static final byte[] SALT = "inventory-erp-lp-evidence-v1".getBytes(StandardCharsets.UTF_8);
    private static final int IV_BYTES = 12;
    private static final int TAG_BITS = 128;

    /** Why a stored clip could not be opened. */
    public static final class IntegrityException extends Exception {
        public IntegrityException(String message) {
            super(message);
        }
    }

    private final SecretKeySpec key;
    private final String keyId;
    private final SecureRandom random = new SecureRandom();

    public LpEvidenceCipher(@Value("${LP_EVIDENCE_KEY:}") String evidenceKey,
            @Value("${ENCRYPTION_KEY:}") String encryptionKey,
            @Value("${app.jwt.access-secret:}") String accessSecret) {
        String secret = !evidenceKey.isBlank() ? evidenceKey : !encryptionKey.isBlank() ? encryptionKey : accessSecret;
        if (secret == null || secret.isBlank()) {
            throw new IllegalStateException("Evidence encryption needs LP_EVIDENCE_KEY, ENCRYPTION_KEY or"
                    + " JWT_ACCESS_SECRET. Refusing to start.");
        }
        byte[] derived = SCrypt.generate(secret.getBytes(StandardCharsets.UTF_8), SALT, 16384, 8, 1, 32);
        this.key = new SecretKeySpec(derived, "AES");
        this.keyId = sha256(derived).substring(0, 16);
    }

    /** Identifies the key (not the key itself): stored with each clip. */
    public String keyId() {
        return keyId;
    }

    public byte[] encrypt(String evidenceId, byte[] plain) {
        try {
            byte[] iv = new byte[IV_BYTES];
            random.nextBytes(iv);
            Cipher cipher = Cipher.getInstance("AES/GCM/NoPadding");
            cipher.init(Cipher.ENCRYPT_MODE, key, new GCMParameterSpec(TAG_BITS, iv));
            cipher.updateAAD(evidenceId.getBytes(StandardCharsets.UTF_8));
            byte[] sealed = cipher.doFinal(plain);
            return ByteBuffer.allocate(MAGIC.length + IV_BYTES + sealed.length).put(MAGIC).put(iv).put(sealed).array();
        } catch (GeneralSecurityException e) {
            throw new IllegalStateException(e);
        }
    }

    /** AI-3: the clip as {@code LPE2} chunks (see the class comment). */
    public byte[] encryptChunked(String evidenceId, byte[] plain) {
        return encryptChunked(evidenceId, plain, CHUNK);
    }

    byte[] encryptChunked(String evidenceId, byte[] plain, int chunkSize) {
        int count = Math.max(1, (plain.length + chunkSize - 1) / chunkSize);
        ByteBuffer header = ByteBuffer.allocate(HEADER2).put(MAGIC2).putInt(chunkSize).putInt(count)
                .putLong(plain.length).put(java.util.HexFormat.of().parseHex(sha256(plain)));
        byte[] head = header.array();
        ByteBuffer out = ByteBuffer.allocate(HEADER2 + plain.length + count * (IV_BYTES + TAG_BITS / 8)).put(head);
        try {
            for (int i = 0; i < count; i++) {
                int from = i * chunkSize;
                int len = Math.min(chunkSize, plain.length - from);
                byte[] iv = new byte[IV_BYTES];
                random.nextBytes(iv);
                Cipher cipher = Cipher.getInstance("AES/GCM/NoPadding");
                cipher.init(Cipher.ENCRYPT_MODE, key, new GCMParameterSpec(TAG_BITS, iv));
                cipher.updateAAD(chunkAad(evidenceId, head, i, i == count - 1));
                out.put(iv).put(cipher.doFinal(plain, from, len));
            }
        } catch (GeneralSecurityException e) {
            throw new IllegalStateException(e);
        }
        return out.array();
    }

    private static byte[] chunkAad(String evidenceId, byte[] header, int index, boolean last) {
        byte[] id = evidenceId.getBytes(StandardCharsets.UTF_8);
        return ByteBuffer.allocate(id.length + header.length + 5).put(id).put(header).putInt(index)
                .put((byte) (last ? 1 : 0)).array();
    }

    private record Layout(byte[] header, int chunkSize, int count, long plainLength, byte[] sha) {}

    private static boolean isV2(byte[] stored) {
        return stored != null && stored.length >= HEADER2
                && Arrays.equals(Arrays.copyOfRange(stored, 0, MAGIC2.length), MAGIC2);
    }

    private static Layout layout(byte[] stored) throws IntegrityException {
        ByteBuffer b = ByteBuffer.wrap(stored);
        b.position(MAGIC2.length);
        int chunkSize = b.getInt();
        int count = b.getInt();
        long plainLength = b.getLong();
        byte[] sha = new byte[32];
        b.get(sha);
        long expectedCount = Math.max(1, (plainLength + chunkSize - 1) / Math.max(1, chunkSize));
        long expectedSize = HEADER2 + plainLength + (long) count * (IV_BYTES + TAG_BITS / 8);
        if (chunkSize <= 0 || plainLength < 0 || count != expectedCount || stored.length != expectedSize) {
            throw new IntegrityException("The stored clip is truncated or its header was altered");
        }
        return new Layout(Arrays.copyOfRange(stored, 0, HEADER2), chunkSize, count, plainLength, sha);
    }

    private byte[] chunk(String evidenceId, byte[] stored, Layout l, int i) throws IntegrityException {
        long plainFrom = (long) i * l.chunkSize();
        int len = (int) Math.min(l.chunkSize(), l.plainLength() - plainFrom);
        int at = (int) (HEADER2 + plainFrom + (long) i * (IV_BYTES + TAG_BITS / 8));
        try {
            Cipher cipher = Cipher.getInstance("AES/GCM/NoPadding");
            cipher.init(Cipher.DECRYPT_MODE, key, new GCMParameterSpec(TAG_BITS, stored, at, IV_BYTES));
            cipher.updateAAD(chunkAad(evidenceId, l.header(), i, i == l.count() - 1));
            return cipher.doFinal(stored, at + IV_BYTES, len + TAG_BITS / 8);
        } catch (javax.crypto.AEADBadTagException e) {
            throw new IntegrityException("The stored clip failed its authentication check");
        } catch (GeneralSecurityException e) {
            throw new IllegalStateException(e);
        }
    }

    /** Length of the plain clip without decrypting it. */
    public long plainLength(byte[] stored) throws IntegrityException {
        if (isV2(stored)) {
            return layout(stored).plainLength();
        }
        if (stored == null || stored.length < MAGIC.length + IV_BYTES + TAG_BITS / 8) {
            throw new IntegrityException("The stored clip is not in the evidence format");
        }
        return stored.length - MAGIC.length - IV_BYTES - TAG_BITS / 8;
    }

    /**
     * Plain bytes {@code from}..{@code toInclusive}. {@code LPE2}: only the chunks the range covers are decrypted and
     * each is authenticated (the whole-clip SHA-256 is checked on full reads only). {@code LPE1}: decrypted whole.
     */
    public byte[] decryptRange(String evidenceId, byte[] stored, long from, long toInclusive)
            throws IntegrityException {
        if (!isV2(stored)) {
            byte[] all = decrypt(evidenceId, stored);
            return Arrays.copyOfRange(all, (int) from, (int) Math.min(all.length, toInclusive + 1));
        }
        Layout l = layout(stored);
        if (from < 0 || toInclusive < from || toInclusive >= l.plainLength()) {
            throw new IllegalArgumentException("range outside the clip");
        }
        int first = (int) (from / l.chunkSize());
        int last = (int) (toInclusive / l.chunkSize());
        java.io.ByteArrayOutputStream out = new java.io.ByteArrayOutputStream((int) (toInclusive - from + 1));
        for (int i = first; i <= last; i++) {
            byte[] plain = chunk(evidenceId, stored, l, i);
            long base = (long) i * l.chunkSize();
            int a = (int) Math.max(0, from - base);
            int b = (int) Math.min(plain.length, toInclusive - base + 1);
            out.write(plain, a, b - a);
        }
        return out.toByteArray();
    }

    /** The clip, or an {@link IntegrityException} when the stored bytes are not what was stored. */
    public byte[] decrypt(String evidenceId, byte[] stored) throws IntegrityException {
        if (isV2(stored)) {
            Layout l = layout(stored);
            java.io.ByteArrayOutputStream out = new java.io.ByteArrayOutputStream((int) l.plainLength());
            for (int i = 0; i < l.count(); i++) {
                out.writeBytes(chunk(evidenceId, stored, l, i));
            }
            byte[] plain = out.toByteArray();
            if (!Arrays.equals(java.util.HexFormat.of().parseHex(sha256(plain)), l.sha())) {
                throw new IntegrityException("The stored clip does not match its manifest");
            }
            return plain;
        }
        if (stored == null || stored.length < MAGIC.length + IV_BYTES + TAG_BITS / 8
                || !Arrays.equals(Arrays.copyOfRange(stored, 0, MAGIC.length), MAGIC)) {
            throw new IntegrityException("The stored clip is not in the evidence format");
        }
        try {
            Cipher cipher = Cipher.getInstance("AES/GCM/NoPadding");
            cipher.init(Cipher.DECRYPT_MODE, key, new GCMParameterSpec(TAG_BITS, stored, MAGIC.length, IV_BYTES));
            cipher.updateAAD(evidenceId.getBytes(StandardCharsets.UTF_8));
            return cipher.doFinal(stored, MAGIC.length + IV_BYTES, stored.length - MAGIC.length - IV_BYTES);
        } catch (javax.crypto.AEADBadTagException e) {
            throw new IntegrityException("The stored clip failed its authentication check");
        } catch (GeneralSecurityException e) {
            throw new IllegalStateException(e);
        }
    }

    /**
     * A key for another purpose derived from the evidence key (HMAC-SHA256 of the purpose), so every API instance of
     * a deployment derives the same one. Used to sign live view links (LP1).
     */
    public byte[] subkey(String purpose) {
        try {
            javax.crypto.Mac mac = javax.crypto.Mac.getInstance("HmacSHA256");
            mac.init(new SecretKeySpec(key.getEncoded(), "HmacSHA256"));
            return mac.doFinal(purpose.getBytes(StandardCharsets.UTF_8));
        } catch (GeneralSecurityException e) {
            throw new IllegalStateException(e);
        }
    }

    public static String sha256(byte[] bytes) {
        try {
            return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(bytes));
        } catch (NoSuchAlgorithmException e) {
            throw new IllegalStateException(e);
        }
    }
}
