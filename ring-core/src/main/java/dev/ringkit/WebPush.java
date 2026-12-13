package dev.ringkit;

import java.math.BigInteger;
import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.security.AlgorithmParameters;
import java.security.KeyFactory;
import java.security.KeyPair;
import java.security.KeyPairGenerator;
import java.security.PrivateKey;
import java.security.PublicKey;
import java.security.SecureRandom;
import java.security.interfaces.ECPublicKey;
import java.security.spec.ECGenParameterSpec;
import java.security.spec.ECParameterSpec;
import java.security.spec.ECPoint;
import java.security.spec.ECPublicKeySpec;
import java.security.spec.PKCS8EncodedKeySpec;
import java.util.Arrays;
import java.util.Base64;

import javax.crypto.Cipher;
import javax.crypto.KeyAgreement;
import javax.crypto.Mac;
import javax.crypto.spec.GCMParameterSpec;
import javax.crypto.spec.SecretKeySpec;

/**
 * Web push keys and the "aesgcm" content encoding (draft-ietf-webpush-encryption-03 / draft-ietf-httpbis-encryption-
 * encoding-03), which is what FCM uses for a browser-style registration.
 */
final class WebPush {
    /** Our receiving key pair (P-256) and the 16-byte auth secret. */
    static final class Keys {
        final PrivateKey privateKey;
        final byte[] publicKey;   // uncompressed point, 65 bytes
        final byte[] authSecret;  // 16 bytes

        Keys(PrivateKey privateKey, byte[] publicKey, byte[] authSecret) {
            this.privateKey = privateKey;
            this.publicKey = publicKey;
            this.authSecret = authSecret;
        }

        String privateKeyPkcs8() {
            return Base64.getEncoder().encodeToString(privateKey.getEncoded());
        }

        static Keys restore(String pkcs8, String publicKey, String authSecret) throws Exception {
            PrivateKey priv = KeyFactory.getInstance("EC").generatePrivate(
                    new PKCS8EncodedKeySpec(Base64.getDecoder().decode(pkcs8)));
            return new Keys(priv, Base64.getDecoder().decode(publicKey), Base64.getDecoder().decode(authSecret));
        }
    }

    private WebPush() {
    }

    static Keys createKeys() throws Exception {
        KeyPairGenerator g = KeyPairGenerator.getInstance("EC");
        g.initialize(new ECGenParameterSpec("secp256r1"));
        KeyPair pair = g.generateKeyPair();
        byte[] auth = new byte[16];
        new SecureRandom().nextBytes(auth);
        return new Keys(pair.getPrivate(), uncompressed((ECPublicKey) pair.getPublic()), auth);
    }

    static String base64Url(byte[] data) {
        return Base64.getUrlEncoder().withoutPadding().encodeToString(data);
    }

    static byte[] fromBase64Url(String s) {
        s = s.trim().replace('+', '-').replace('/', '_');
        while (s.endsWith("=")) s = s.substring(0, s.length() - 1);
        return Base64.getUrlDecoder().decode(s);
    }

    /** Decrypts an FCM message body, given the crypto-key ("dh=...") and encryption ("salt=...") headers. */
    static byte[] decrypt(byte[] raw, String cryptoKeyHeader, String encryptionHeader, Keys keys) throws Exception {
        byte[] senderPub = fromBase64Url(param(cryptoKeyHeader, "dh"));
        byte[] salt = fromBase64Url(param(encryptionHeader, "salt"));
        String rsParam = param(encryptionHeader, "rs");
        int rs = rsParam == null ? 4096 : Integer.parseInt(rsParam);

        KeyAgreement ka = KeyAgreement.getInstance("ECDH");
        ka.init(keys.privateKey);
        ka.doPhase(publicKey(senderPub), true);
        byte[] shared = ka.generateSecret();

        byte[] ikm = hkdf(keys.authSecret, shared, concat(ascii("Content-Encoding: auth"), new byte[]{0}), 32);
        byte[] context = concat(ascii("P-256"), new byte[]{0}, length16(keys.publicKey), keys.publicKey,
                length16(senderPub), senderPub);
        byte[] cek = hkdf(salt, ikm, concat(ascii("Content-Encoding: aesgcm"), new byte[]{0}, context), 16);
        byte[] nonce = hkdf(salt, ikm, concat(ascii("Content-Encoding: nonce"), new byte[]{0}, context), 12);

        // Records of rs+16 bytes; each starts with a 2-byte padding length, then the padding, then the data.
        java.io.ByteArrayOutputStream out = new java.io.ByteArrayOutputStream();
        int record = rs + 16;
        for (int start = 0, seq = 0; start < raw.length; start += record, seq++) {
            byte[] chunk = Arrays.copyOfRange(raw, start, Math.min(raw.length, start + record));
            Cipher c = Cipher.getInstance("AES/GCM/NoPadding");
            c.init(Cipher.DECRYPT_MODE, new SecretKeySpec(cek, "AES"), new GCMParameterSpec(128, recordNonce(nonce, seq)));
            byte[] plain = c.doFinal(chunk);
            int pad = ((plain[0] & 0xFF) << 8) | (plain[1] & 0xFF);
            out.write(plain, 2 + pad, plain.length - 2 - pad);
        }
        return out.toByteArray();
    }

    private static byte[] recordNonce(byte[] base, int seq) {
        byte[] n = base.clone();
        for (int i = 0; i < 6; i++) n[11 - i] ^= (byte) ((long) seq >>> (8 * i));
        return n;
    }

    private static String param(String header, String name) {
        if (header == null) return null;
        for (String part : header.split("[;,]")) {
            int eq = part.indexOf('=');
            if (eq > 0 && part.substring(0, eq).trim().equalsIgnoreCase(name)) {
                return part.substring(eq + 1).trim().replace("\"", "");
            }
        }
        return null;
    }

    private static byte[] hkdf(byte[] salt, byte[] ikm, byte[] info, int length) throws Exception {
        Mac mac = Mac.getInstance("HmacSHA256");
        mac.init(new SecretKeySpec(salt, "HmacSHA256"));
        byte[] prk = mac.doFinal(ikm);
        mac.init(new SecretKeySpec(prk, "HmacSHA256"));
        mac.update(info);
        mac.update((byte) 1);
        return Arrays.copyOf(mac.doFinal(), length);
    }

    private static PublicKey publicKey(byte[] uncompressed) throws Exception {
        AlgorithmParameters params = AlgorithmParameters.getInstance("EC");
        params.init(new ECGenParameterSpec("secp256r1"));
        ECParameterSpec spec = params.getParameterSpec(ECParameterSpec.class);
        BigInteger x = new BigInteger(1, Arrays.copyOfRange(uncompressed, 1, 33));
        BigInteger y = new BigInteger(1, Arrays.copyOfRange(uncompressed, 33, 65));
        return KeyFactory.getInstance("EC").generatePublic(new ECPublicKeySpec(new ECPoint(x, y), spec));
    }

    private static byte[] uncompressed(ECPublicKey key) {
        byte[] out = new byte[65];
        out[0] = 4;
        byte[] x = unsigned32(key.getW().getAffineX()), y = unsigned32(key.getW().getAffineY());
        System.arraycopy(x, 0, out, 1, 32);
        System.arraycopy(y, 0, out, 33, 32);
        return out;
    }

    private static byte[] unsigned32(BigInteger v) {
        byte[] b = v.toByteArray();
        if (b.length == 32) return b;
        byte[] out = new byte[32];
        if (b.length > 32) System.arraycopy(b, b.length - 32, out, 0, 32);
        else System.arraycopy(b, 0, out, 32 - b.length, b.length);
        return out;
    }

    private static byte[] length16(byte[] b) {
        return ByteBuffer.allocate(2).putShort((short) b.length).array();
    }

    private static byte[] ascii(String s) {
        return s.getBytes(StandardCharsets.US_ASCII);
    }

    private static byte[] concat(byte[]... parts) {
        int n = 0;
        for (byte[] p : parts) n += p.length;
        byte[] out = new byte[n];
        int pos = 0;
        for (byte[] p : parts) {
            System.arraycopy(p, 0, out, pos, p.length);
            pos += p.length;
        }
        return out;
    }
}
