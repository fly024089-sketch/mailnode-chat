package com.hhhj.mailnode.core;

import java.nio.charset.Charset;
import java.security.KeyFactory;
import java.security.KeyPair;
import java.security.KeyPairGenerator;
import java.security.PrivateKey;
import java.security.PublicKey;
import java.security.Signature;
import java.security.spec.ECGenParameterSpec;
import java.security.spec.PKCS8EncodedKeySpec;
import java.security.spec.X509EncodedKeySpec;

/** EC P-256 node identity: signs node/mail messages, peers verify (TOFU pinning). */
public class CryptoIdentity {
    private static final Charset UTF8 = Charset.forName("UTF-8");
    private final PrivateKey privateKey;
    private final PublicKey publicKey;
    public final String publicKeyB64;
    public final String privateKeyB64;

    private CryptoIdentity(PrivateKey priv, PublicKey pub) {
        this.privateKey = priv;
        this.publicKey = pub;
        this.publicKeyB64 = java.util.Base64.getEncoder().encodeToString(pub.getEncoded());
        this.privateKeyB64 = java.util.Base64.getEncoder().encodeToString(priv.getEncoded());
    }

    public static CryptoIdentity generate() throws Exception {
        KeyPairGenerator g = KeyPairGenerator.getInstance("EC");
        g.initialize(new ECGenParameterSpec("secp256r1"));
        KeyPair kp = g.generateKeyPair();
        return new CryptoIdentity(kp.getPrivate(), kp.getPublic());
    }

    public static CryptoIdentity fromStored(String privB64, String pubB64) throws Exception {
        KeyFactory kf = KeyFactory.getInstance("EC");
        PrivateKey priv = kf.generatePrivate(
                new PKCS8EncodedKeySpec(java.util.Base64.getDecoder().decode(privB64)));
        PublicKey pub = kf.generatePublic(
                new X509EncodedKeySpec(java.util.Base64.getDecoder().decode(pubB64)));
        return new CryptoIdentity(priv, pub);
    }

    /** Load from store or generate + persist a fresh identity. */
    public static CryptoIdentity loadOrCreate(Store store) {
        try {
            if (store.privateKeyB64.length() > 0 && store.publicKeyB64.length() > 0) {
                return fromStored(store.privateKeyB64, store.publicKeyB64);
            }
        } catch (Exception ignored) {
        }
        try {
            CryptoIdentity id = generate();
            store.privateKeyB64 = id.privateKeyB64;
            store.publicKeyB64 = id.publicKeyB64;
            store.save();
            return id;
        } catch (Exception e) {
            throw new IllegalStateException("无法生成节点密钥对: " + e.getMessage(), e);
        }
    }

    public PrivateKey privateKey() { return privateKey; }
    public PublicKey publicKey() { return publicKey; }

    public String sign(String payload) throws Exception {
        Signature s = Signature.getInstance("SHA256withECDSA");
        s.initSign(privateKey);
        s.update(payload.getBytes(UTF8));
        return java.util.Base64.getEncoder().encodeToString(s.sign());
    }

    public static boolean verify(String publicKeyB64, String payload, String signatureB64) {
        try {
            if (publicKeyB64 == null || publicKeyB64.length() == 0
                    || signatureB64 == null || signatureB64.length() == 0) return false;
            KeyFactory kf = KeyFactory.getInstance("EC");
            PublicKey pub = kf.generatePublic(new X509EncodedKeySpec(
                    java.util.Base64.getDecoder().decode(publicKeyB64)));
            Signature s = Signature.getInstance("SHA256withECDSA");
            s.initVerify(pub);
            s.update(payload.getBytes(UTF8));
            return s.verify(java.util.Base64.getDecoder().decode(signatureB64));
        } catch (Exception e) {
            return false;
        }
    }

    /** Canonical string that gets signed for a chat message. */
    public static String canonical(String id, String from, String to, long timestamp, String body) {
        return "mailnode/1\n" + id + "\n" + from.toLowerCase() + "\n" + to.toLowerCase()
                + "\n" + timestamp + "\n" + body;
    }

    /** Canonical string signed for relay/UDP/node envelopes (any type). */
    public static String canonicalEnvelope(String type, String id, String from, String to,
                                           long timestamp, String payloadOrCipherHash) {
        return "mailnode-env/1\n" + type + "\n" + id + "\n" + from.toLowerCase()
                + "\n" + to.toLowerCase() + "\n" + timestamp + "\n" + payloadOrCipherHash;
    }

    public String shortFingerprint() {
        String p = publicKeyB64;
        return p.length() > 16 ? p.substring(0, 8) + "…" + p.substring(p.length() - 8) : p;
    }
}
