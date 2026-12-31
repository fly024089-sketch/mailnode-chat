package com.hhhj.mailnode.core;

import java.nio.charset.Charset;
import javax.crypto.KeyAgreement;
import java.security.KeyFactory;
import java.security.KeyPair;
import java.security.KeyPairGenerator;
import java.security.MessageDigest;
import java.security.PrivateKey;
import java.security.PublicKey;
import java.security.SecureRandom;
import java.security.spec.ECGenParameterSpec;
import java.security.spec.PKCS8EncodedKeySpec;
import java.security.spec.X509EncodedKeySpec;
import java.util.LinkedHashMap;
import java.util.Map;
import javax.crypto.Cipher;
import javax.crypto.SecretKeyFactory;
import javax.crypto.spec.GCMParameterSpec;
import javax.crypto.spec.PBEKeySpec;
import javax.crypto.spec.SecretKeySpec;

/**
 * End-to-end encryption helpers.
 *
 * Relay/UDP envelopes: ephemeral ECDH (P-256) with the recipient's pinned
 * identity key, HKDF-ish SHA-256 KDF, AES-256-GCM. The broker/relay only
 * sees ciphertext.
 *
 * Multi-device sync over MQTT: AES-256-GCM with a key derived by PBKDF2
 * from the mailbox address + authorization code, so the broker cannot
 * read sync records either.
 */
public final class CryptoBox {
    private CryptoBox() {}

    private static final Charset UTF8 = Charset.forName("UTF-8");
    private static final SecureRandom RANDOM = new SecureRandom();

    public static String sha256Hex(String s) {
        try {
            MessageDigest md = MessageDigest.getInstance("SHA-256");
            byte[] d = md.digest(s.getBytes(UTF8));
            StringBuilder sb = new StringBuilder();
            for (byte b : d) sb.append(String.format("%02x", b & 0xff));
            return sb.toString();
        } catch (Exception e) {
            throw new IllegalStateException(e);
        }
    }

    /** Topic-safe hash of an email address (never put raw email in topics). */
    public static String emailHash(String email) {
        return sha256Hex(email.trim().toLowerCase());
    }

    public static String fingerprint(String publicKeyB64) {
        if (publicKeyB64 == null || publicKeyB64.length() == 0) return "(无)";
        String h = sha256Hex(publicKeyB64);
        StringBuilder sb = new StringBuilder();
        for (int i = 0; i < 32; i += 4) {
            if (i > 0) sb.append(' ');
            sb.append(h.substring(i, i + 4).toUpperCase());
        }
        return sb.toString();
    }

    // ---- ECDH + AES-GCM envelope encryption ----

    /** Encrypt plaintext for recipient public key. Returns {epk, iv, ct} Base64 map. */
    public static Map<String, Object> encryptFor(String recipientPublicKeyB64, String plaintext)
            throws Exception {
        KeyPairGenerator g = KeyPairGenerator.getInstance("EC");
        g.initialize(new ECGenParameterSpec("secp256r1"));
        KeyPair ephemeral = g.generateKeyPair();
        byte[] key = deriveEcdhKey(ephemeral.getPrivate(), recipientPublicKeyB64);
        byte[] iv = new byte[12];
        RANDOM.nextBytes(iv);
        Cipher cipher = Cipher.getInstance("AES/GCM/NoPadding");
        cipher.init(Cipher.ENCRYPT_MODE, new SecretKeySpec(key, "AES"),
                new GCMParameterSpec(128, iv));
        byte[] ct = cipher.doFinal(plaintext.getBytes(UTF8));
        Map<String, Object> out = new LinkedHashMap<String, Object>();
        out.put("epk", java.util.Base64.getEncoder()
                .encodeToString(ephemeral.getPublic().getEncoded()));
        out.put("iv", java.util.Base64.getEncoder().encodeToString(iv));
        out.put("ct", java.util.Base64.getEncoder().encodeToString(ct));
        return out;
    }

    /** Decrypt with my identity private key. Throws on tamper/wrong key. */
    public static String decryptWith(CryptoIdentity identity, Map<String, Object> enc)
            throws Exception {
        String epk = Json.str(enc, "epk", "");
        byte[] iv = java.util.Base64.getDecoder().decode(Json.str(enc, "iv", ""));
        byte[] ct = java.util.Base64.getDecoder().decode(Json.str(enc, "ct", ""));
        byte[] key = deriveEcdhKey(identity.privateKey(), epk);
        Cipher cipher = Cipher.getInstance("AES/GCM/NoPadding");
        cipher.init(Cipher.DECRYPT_MODE, new SecretKeySpec(key, "AES"),
                new GCMParameterSpec(128, iv));
        return new String(cipher.doFinal(ct), UTF8);
    }

    private static byte[] deriveEcdhKey(PrivateKey priv, String peerPublicKeyB64)
            throws Exception {
        KeyFactory kf = KeyFactory.getInstance("EC");
        PublicKey pub = kf.generatePublic(new X509EncodedKeySpec(
                java.util.Base64.getDecoder().decode(peerPublicKeyB64)));
        KeyAgreement ka = KeyAgreement.getInstance("ECDH");
        ka.init(priv);
        ka.doPhase(pub, true);
        byte[] secret = ka.generateSecret();
        MessageDigest md = MessageDigest.getInstance("SHA-256");
        md.update("mailnode-ecdh-v1".getBytes(UTF8));
        md.update(secret);
        return md.digest();
    }

    // ---- PBKDF2 + AES-GCM (sync records) ----

    private static byte[] syncKey(String email, String password) throws Exception {
        PBEKeySpec spec = new PBEKeySpec(password.toCharArray(),
                ("mailnode-sync-v1:" + email.trim().toLowerCase()).getBytes(UTF8),
                60000, 256);
        SecretKeyFactory f = SecretKeyFactory.getInstance("PBKDF2WithHmacSHA256");
        return f.generateSecret(spec).getEncoded();
    }

    public static Map<String, Object> encryptSync(String email, String password, String plaintext)
            throws Exception {
        byte[] iv = new byte[12];
        RANDOM.nextBytes(iv);
        Cipher cipher = Cipher.getInstance("AES/GCM/NoPadding");
        cipher.init(Cipher.ENCRYPT_MODE,
                new SecretKeySpec(syncKey(email, password), "AES"),
                new GCMParameterSpec(128, iv));
        byte[] ct = cipher.doFinal(plaintext.getBytes(UTF8));
        Map<String, Object> out = new LinkedHashMap<String, Object>();
        out.put("iv", java.util.Base64.getEncoder().encodeToString(iv));
        out.put("ct", java.util.Base64.getEncoder().encodeToString(ct));
        return out;
    }

    public static String decryptSync(String email, String password, Map<String, Object> enc)
            throws Exception {
        byte[] iv = java.util.Base64.getDecoder().decode(Json.str(enc, "iv", ""));
        byte[] ct = java.util.Base64.getDecoder().decode(Json.str(enc, "ct", ""));
        Cipher cipher = Cipher.getInstance("AES/GCM/NoPadding");
        cipher.init(Cipher.DECRYPT_MODE,
                new SecretKeySpec(syncKey(email, password), "AES"),
                new GCMParameterSpec(128, iv));
        return new String(cipher.doFinal(ct), UTF8);
    }

    static PrivateKey privateKeyFromB64(String b64) throws Exception {
        KeyFactory kf = KeyFactory.getInstance("EC");
        return kf.generatePrivate(new PKCS8EncodedKeySpec(
                java.util.Base64.getDecoder().decode(b64)));
    }
}
