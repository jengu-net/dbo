package cloud.jengu.dbo.maintenance;

import javax.crypto.Cipher;
import javax.crypto.KeyGenerator;
import javax.crypto.SecretKey;
import javax.crypto.spec.GCMParameterSpec;
import javax.crypto.spec.SecretKeySpec;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.security.KeyFactory;
import java.security.KeyPair;
import java.security.KeyPairGenerator;
import java.security.PrivateKey;
import java.security.PublicKey;
import java.security.SecureRandom;
import java.security.spec.PKCS8EncodedKeySpec;
import java.security.spec.X509EncodedKeySpec;
import javax.crypto.KeyAgreement;
import javax.crypto.Mac;
import java.util.Base64;

/**
 * Owner-key envelope encryption (§11, REQ-DBO-MNT-OWNER-KEY-ENCRYPTION):
 * a random AES-256-GCM data key encrypts the archive; the data key is wrapped
 * for the tenant owner. The platform operates backups it cannot read; restore
 * structurally requires the owner. JDK crypto only.
 *
 * <p>The data key is wrapped one of two ways, said by the key handed in:
 * <ul>
 *   <li><b>the owner's master key</b> — 32 bytes, AES-GCM; the same key seals
 *       and opens, so whoever takes the archive could also open it;</li>
 *   <li><b>the owner's public key</b> — an X25519 key, X.509-encoded: the data
 *       key is wrapped under a key agreed between a fresh key pair and the
 *       owner's, so the archive is taken with nothing that opens it, and only
 *       the owner's private key (PKCS#8) opens it
 *       (REQ-DBO-MNT-BACKUP-TAKEN-WITHOUT-WHAT-OPENS-IT). A store can then be
 *       given the public key and back a tenant up every night unattended.</li>
 * </ul>
 * The header names the wrapping, so an archive opens with whichever key it was
 * sealed for, and one sealed before public keys existed opens as it always did.
 *
 * File layout: "DBO1" | int headerLen | headerJson | ciphertext.
 */
public final class SealedArchive {

    private static final byte[] MAGIC = "DBO1".getBytes(StandardCharsets.US_ASCII);
    private static final SecureRandom RANDOM = new SecureRandom();

    private SealedArchive() {}

    public static void seal(byte[] plainArchive, byte[] ownerKey, OutputStream out)
            throws IOException {
        try {
            SecretKey dataKey = KeyGenerator.getInstance("AES").generateKey();
            byte[] dataIv = new byte[12];
            RANDOM.nextBytes(dataIv);
            Cipher data = Cipher.getInstance("AES/GCM/NoPadding");
            data.init(Cipher.ENCRYPT_MODE, dataKey, new GCMParameterSpec(128, dataIv));
            byte[] ciphertext = data.doFinal(plainArchive);
            byte[] headerBytes = header(wrapped(dataKey, ownerKey), dataIv);

            out.write(MAGIC);
            out.write(ByteBuffer.allocate(4).putInt(headerBytes.length).array());
            out.write(headerBytes);
            out.write(ciphertext);
        } catch (java.security.GeneralSecurityException e) {
            throw new IllegalStateException("sealing failed", e);
        }
    }

    /**
     * Throws on a wrong owner key (GCM authentication failure), or on a key of
     * the wrong kind for how the archive was sealed.
     */
    public static byte[] open(InputStream in, byte[] ownerKey) throws IOException {
        byte[] magic = in.readNBytes(4);
        if (!java.util.Arrays.equals(magic, MAGIC)) {
            throw new IllegalArgumentException("not a DBO sealed archive");
        }
        int headerLen = ByteBuffer.wrap(in.readNBytes(4)).getInt();
        String header = new String(in.readNBytes(headerLen), StandardCharsets.UTF_8);
        byte[] dataIv = unb64(field(header, "dataIv"));
        ByteArrayOutputStream ciphertext = new ByteArrayOutputStream();
        in.transferTo(ciphertext);
        try {
            byte[] dataKey = unwrapped(header, ownerKey);

            Cipher data = Cipher.getInstance("AES/GCM/NoPadding");
            data.init(Cipher.DECRYPT_MODE, new SecretKeySpec(dataKey, "AES"),
                    new GCMParameterSpec(128, dataIv));
            return data.doFinal(ciphertext.toByteArray());
        } catch (java.security.GeneralSecurityException e) {
            throw new IllegalArgumentException("cannot open archive: wrong owner key?", e);
        }
    }


    /**
     * Seals as the caller writes: the archive never exists whole in
     * memory, in plaintext or in ciphertext.
     *
     * <p>The wire format is unchanged — magic, header, ciphertext — so an
     * archive sealed this way opens with either reader. Closing the returned
     * stream writes the GCM tag; not closing it produces a truncated archive
     * that will fail to open, which is the correct outcome.
     */
    public static OutputStream sealing(byte[] ownerKey, OutputStream out) throws IOException {
        try {
            SecretKey dataKey = KeyGenerator.getInstance("AES").generateKey();
            byte[] dataIv = new byte[12];
            RANDOM.nextBytes(dataIv);
            Cipher data = Cipher.getInstance("AES/GCM/NoPadding");
            data.init(Cipher.ENCRYPT_MODE, dataKey, new GCMParameterSpec(128, dataIv));
            byte[] headerBytes = header(wrapped(dataKey, ownerKey), dataIv);
            out.write(MAGIC);
            out.write(ByteBuffer.allocate(4).putInt(headerBytes.length).array());
            out.write(headerBytes);
            return new javax.crypto.CipherOutputStream(out, data);
        } catch (java.security.GeneralSecurityException e) {
            throw new IllegalStateException("sealing failed", e);
        }
    }

    /**
     * Opens as the caller reads.
     *
     * <p>Deliberately NOT {@code CipherInputStream}: that class swallows the
     * AEAD tag failure on close, so a tampered or truncated archive reads as
     * a short, clean stream. Silent truncation is the worst possible failure
     * for a restore — the destination would look successful and be missing
     * whatever came after the edit. This stream calls {@code doFinal}
     * explicitly and lets the failure out.
     *
     * <p>The tag arrives at the END, so the reader necessarily handles
     * unauthenticated plaintext until then. That is why verification is a
     * separate pass and import runs in a transaction that can roll back.
     */
    public static InputStream opening(InputStream in, byte[] ownerKey) throws IOException {
        byte[] magic = in.readNBytes(4);
        if (!java.util.Arrays.equals(magic, MAGIC)) {
            throw new IllegalArgumentException("not a DBO sealed archive");
        }
        int headerLen = ByteBuffer.wrap(in.readNBytes(4)).getInt();
        String header = new String(in.readNBytes(headerLen), StandardCharsets.UTF_8);
        try {
            byte[] dataKey = unwrapped(header, ownerKey);

            Cipher data = Cipher.getInstance("AES/GCM/NoPadding");
            data.init(Cipher.DECRYPT_MODE, new SecretKeySpec(dataKey, "AES"),
                    new GCMParameterSpec(128, unb64(field(header, "dataIv"))));
            return new AuthenticatedInput(in, data);
        } catch (java.security.GeneralSecurityException e) {
            throw new IllegalArgumentException("cannot open archive: wrong owner key?", e);
        }
    }

    /** Decrypts on demand and refuses to end quietly on a bad tag. */
    private static final class AuthenticatedInput extends InputStream {
        private final InputStream source;
        private final Cipher cipher;
        private final byte[] chunk = new byte[8192];
        private byte[] pending = new byte[0];
        private int at;
        private boolean finished;

        AuthenticatedInput(InputStream source, Cipher cipher) {
            this.source = source;
            this.cipher = cipher;
        }

        @Override
        public int read() throws IOException {
            byte[] one = new byte[1];
            return read(one, 0, 1) == -1 ? -1 : one[0] & 0xff;
        }

        @Override
        public int read(byte[] into, int off, int len) throws IOException {
            while (at >= pending.length) {
                if (finished) {
                    return -1;
                }
                int n = source.read(chunk);
                if (n == -1) {
                    try {
                        pending = cipher.doFinal();
                    } catch (java.security.GeneralSecurityException e) {
                        // The one failure that must never be swallowed.
                        throw new IOException("archive failed authentication — it was truncated "
                                + "or altered after sealing", e);
                    }
                    finished = true;
                } else {
                    byte[] out = cipher.update(chunk, 0, n);
                    pending = out == null ? new byte[0] : out;
                }
                at = 0;
            }
            int take = Math.min(len, pending.length - at);
            System.arraycopy(pending, at, into, off, take);
            at += take;
            return take;
        }

        @Override
        public void close() throws IOException {
            source.close();
        }
    }

    /**
     * A new key pair for an owner to seal to: hand the public key
     * ({@link KeyPair#getPublic()}{@code .getEncoded()}, X.509) to whoever takes
     * the archives, and keep the private key ({@code getPrivate().getEncoded()},
     * PKCS#8) where only the owner reaches it — it alone opens them.
     */
    public static KeyPair ownerKeyPair() {
        try {
            return KeyPairGenerator.getInstance(CURVE).generateKeyPair();
        } catch (java.security.GeneralSecurityException e) {
            throw new IllegalStateException("no " + CURVE + " in this JDK", e);
        }
    }

    private static final String CURVE = "X25519";
    /** How the data key was wrapped, when it was wrapped for a public key. */
    private static final String TO_PUBLIC_KEY = "X25519-HKDF-SHA256-A256GCM";
    private static final byte[] INFO = "dbo sealed archive, data key wrap, v1"
            .getBytes(StandardCharsets.US_ASCII);

    /** The data key wrapped for the owner, as the header's fields. */
    private static String wrapped(SecretKey dataKey, byte[] ownerKey)
            throws java.security.GeneralSecurityException {
        byte[] wrapIv = new byte[12];
        RANDOM.nextBytes(wrapIv);
        if (ownerKey.length == 32) {
            return "\"wrappedKey\":\"%s\",\"wrapIv\":\"%s\"".formatted(
                    b64(aesGcm(Cipher.ENCRYPT_MODE, ownerKey, wrapIv, dataKey.getEncoded())), b64(wrapIv));
        }
        PublicKey owner = publicKey(ownerKey);
        KeyPair ephemeral = KeyPairGenerator.getInstance(CURVE).generateKeyPair();
        byte[] epk = ephemeral.getPublic().getEncoded();
        byte[] kek = agreed(ephemeral.getPrivate(), owner, epk);
        return "\"wrap\":\"%s\",\"epk\":\"%s\",\"wrappedKey\":\"%s\",\"wrapIv\":\"%s\"".formatted(
                TO_PUBLIC_KEY, b64(epk),
                b64(aesGcm(Cipher.ENCRYPT_MODE, kek, wrapIv, dataKey.getEncoded())), b64(wrapIv));
    }

    /** The data key, unwrapped with the key the archive was sealed for. */
    private static byte[] unwrapped(String header, byte[] ownerKey)
            throws java.security.GeneralSecurityException {
        byte[] wrapIv = unb64(field(header, "wrapIv"));
        byte[] wrappedKey = unb64(field(header, "wrappedKey"));
        if (!header.contains("\"wrap\":\"" + TO_PUBLIC_KEY + "\"")) {
            if (ownerKey.length != 32) {
                throw new IllegalArgumentException("this archive was sealed under the owner's "
                        + "master key, and opens only with it");
            }
            return aesGcm(Cipher.DECRYPT_MODE, ownerKey, wrapIv, wrappedKey);
        }
        PrivateKey owner;
        try {
            owner = KeyFactory.getInstance(CURVE).generatePrivate(new PKCS8EncodedKeySpec(ownerKey));
        } catch (java.security.spec.InvalidKeySpecException e) {
            throw new IllegalArgumentException("this archive was sealed to the owner's public key, "
                    + "and opens only with their private key", e);
        }
        byte[] epk = unb64(field(header, "epk"));
        return aesGcm(Cipher.DECRYPT_MODE, agreed(owner, publicKey(epk), epk), wrapIv, wrappedKey);
    }

    private static PublicKey publicKey(byte[] encoded) throws java.security.GeneralSecurityException {
        try {
            return KeyFactory.getInstance(CURVE).generatePublic(new X509EncodedKeySpec(encoded));
        } catch (java.security.spec.InvalidKeySpecException e) {
            throw new IllegalArgumentException("an owner's key is a 32-byte master key or an "
                    + CURVE + " public key, X.509-encoded", e);
        }
    }

    /**
     * The key both sides agree on — X25519, then HKDF-SHA256 over the shared
     * secret, salted with the fresh public key so no two archives share it.
     */
    private static byte[] agreed(PrivateKey mine, PublicKey theirs, byte[] epk)
            throws java.security.GeneralSecurityException {
        KeyAgreement agreement = KeyAgreement.getInstance(CURVE);
        agreement.init(mine);
        agreement.doPhase(theirs, true);
        byte[] shared = agreement.generateSecret();
        Mac extract = Mac.getInstance("HmacSHA256");
        extract.init(new SecretKeySpec(epk, "HmacSHA256"));
        byte[] prk = extract.doFinal(shared);
        Mac expand = Mac.getInstance("HmacSHA256");
        expand.init(new SecretKeySpec(prk, "HmacSHA256"));
        expand.update(INFO);
        expand.update((byte) 1);
        return expand.doFinal();
    }

    private static byte[] aesGcm(int mode, byte[] key, byte[] iv, byte[] input)
            throws java.security.GeneralSecurityException {
        Cipher cipher = Cipher.getInstance("AES/GCM/NoPadding");
        cipher.init(mode, new SecretKeySpec(key, "AES"), new GCMParameterSpec(128, iv));
        return cipher.doFinal(input);
    }

    private static byte[] header(String wrapped, byte[] dataIv) {
        return ("{\"alg\":\"AES-256-GCM\"," + wrapped + ",\"dataIv\":\"" + b64(dataIv) + "\"}")
                .getBytes(StandardCharsets.UTF_8);
    }

    private static String b64(byte[] bytes) {
        return Base64.getEncoder().encodeToString(bytes);
    }

    private static byte[] unb64(String s) {
        return Base64.getDecoder().decode(s);
    }

    private static String field(String json, String name) {
        String needle = "\"" + name + "\":\"";
        int at = json.indexOf(needle);
        if (at < 0) {
            throw new IllegalArgumentException("the archive's header has no " + name);
        }
        int start = at + needle.length();
        return json.substring(start, json.indexOf('"', start));
    }
}
