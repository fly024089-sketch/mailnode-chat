package com.hhhj.mailnode.core;

import java.util.LinkedHashMap;
import java.util.Map;
import java.util.UUID;

public final class Models {
    private Models() {}

    public static final String SEC_SSL = "SSL";
    public static final String SEC_STARTTLS = "STARTTLS";
    public static final String SEC_NONE = "NONE";

    // Delivery channels (Message.via)
    public static final String VIA_UDP = "udp";     // public-internet UDP hole-punch direct
    public static final String VIA_RELAY = "relay"; // MQTT relay (public or self-hosted broker)
    public static final String VIA_NODE = "node";   // LAN / manual node HTTP direct
    public static final String VIA_MAIL = "mail";   // email store-and-forward
    public static final String VIA_SYNC = "sync";   // arrived via multi-device sync

    public static String viaLabel(String via) {
        if (VIA_UDP.equals(via)) return "公网直连";
        if (VIA_RELAY.equals(via)) return "中继";
        if (VIA_NODE.equals(via)) return "局域网节点";
        if (VIA_SYNC.equals(via)) return "同步";
        return "邮箱";
    }

    public static class Account {
        public String email = "";
        public String nickname = "";
        public String password = ""; // authorization code / app password; obfuscated at rest only
        public String imapHost = "";
        public int imapPort = 993;
        public String imapSecurity = SEC_SSL;
        public String smtpHost = "";
        public int smtpPort = 465;
        public String smtpSecurity = SEC_SSL;
        public int avatarColor = -1; // -1 = derive from name
        /** Last endpoint that actually worked after fallback, "host:port:SEC". */
        public String imapWorking = "";
        public String smtpWorking = "";

        public Map<String, Object> toJson(boolean includePasswordObfuscated) {
            Map<String, Object> m = new LinkedHashMap<String, Object>();
            m.put("email", email);
            m.put("nickname", nickname);
            if (includePasswordObfuscated) m.put("passwordObf", Store.obfuscate(password));
            m.put("imapHost", imapHost);
            m.put("imapPort", imapPort);
            m.put("imapSecurity", imapSecurity);
            m.put("smtpHost", smtpHost);
            m.put("smtpPort", smtpPort);
            m.put("smtpSecurity", smtpSecurity);
            m.put("avatarColor", avatarColor);
            m.put("imapWorking", imapWorking);
            m.put("smtpWorking", smtpWorking);
            return m;
        }

        public static Account fromJson(Map<String, Object> m) {
            Account a = new Account();
            a.email = Json.str(m, "email", "");
            a.nickname = Json.str(m, "nickname", "");
            a.password = Store.deobfuscate(Json.str(m, "passwordObf", ""));
            a.imapHost = Json.str(m, "imapHost", "");
            a.imapPort = (int) Json.lng(m, "imapPort", 993);
            a.imapSecurity = Json.str(m, "imapSecurity", SEC_SSL);
            a.smtpHost = Json.str(m, "smtpHost", "");
            a.smtpPort = (int) Json.lng(m, "smtpPort", 465);
            a.smtpSecurity = Json.str(m, "smtpSecurity", SEC_SSL);
            a.avatarColor = (int) Json.lng(m, "avatarColor", -1);
            a.imapWorking = Json.str(m, "imapWorking", "");
            a.smtpWorking = Json.str(m, "smtpWorking", "");
            return a;
        }

        public Account copy() {
            Account a = new Account();
            a.email = email; a.nickname = nickname; a.password = password;
            a.imapHost = imapHost; a.imapPort = imapPort; a.imapSecurity = imapSecurity;
            a.smtpHost = smtpHost; a.smtpPort = smtpPort; a.smtpSecurity = smtpSecurity;
            a.avatarColor = avatarColor; a.imapWorking = imapWorking; a.smtpWorking = smtpWorking;
            return a;
        }
    }

    public static class Contact {
        public String email = "";
        public String nickname = "";
        public String publicKey = ""; // Base64 X.509, TOFU-pinned
        public boolean keyPinned = false;
        public long lastTime = 0;
        public long updatedAt = 0;    // LWW clock for sync
        // Public-node presence (from MQTT presence / LAN discovery)
        public long onlineUntil = 0;  // epoch ms; online while now < onlineUntil
        public long lastOnline = 0;
        public String udpHost = "";   // STUN-mapped candidate
        public int udpPort = 0;
        public String lanHost = "";
        public int nodePort = 0;
        public String deviceName = "";
        public String presenceNote = ""; // e.g. key mismatch warning

        public String displayName() {
            return nickname != null && nickname.length() > 0 ? nickname : email;
        }

        public boolean isOnline() {
            return System.currentTimeMillis() < onlineUntil;
        }

        public Map<String, Object> toJson() {
            Map<String, Object> m = new LinkedHashMap<String, Object>();
            m.put("email", email);
            m.put("nickname", nickname);
            m.put("publicKey", publicKey);
            m.put("keyPinned", keyPinned);
            m.put("lastTime", lastTime);
            m.put("updatedAt", updatedAt);
            m.put("onlineUntil", onlineUntil);
            m.put("lastOnline", lastOnline);
            m.put("udpHost", udpHost);
            m.put("udpPort", udpPort);
            m.put("lanHost", lanHost);
            m.put("nodePort", nodePort);
            m.put("deviceName", deviceName);
            m.put("presenceNote", presenceNote);
            return m;
        }

        public static Contact fromJson(Map<String, Object> m) {
            Contact c = new Contact();
            c.email = Json.str(m, "email", "");
            c.nickname = Json.str(m, "nickname", "");
            c.publicKey = Json.str(m, "publicKey", "");
            c.keyPinned = Json.bool(m, "keyPinned", false);
            c.lastTime = Json.lng(m, "lastTime", 0);
            c.updatedAt = Json.lng(m, "updatedAt", 0);
            c.onlineUntil = Json.lng(m, "onlineUntil", 0);
            c.lastOnline = Json.lng(m, "lastOnline", 0);
            c.udpHost = Json.str(m, "udpHost", "");
            c.udpPort = (int) Json.lng(m, "udpPort", 0);
            c.lanHost = Json.str(m, "lanHost", "");
            c.nodePort = (int) Json.lng(m, "nodePort", 0);
            c.deviceName = Json.str(m, "deviceName", "");
            c.presenceNote = Json.str(m, "presenceNote", "");
            return c;
        }
    }

    public static class Message {
        public static final String STATUS_SENDING = "sending";
        public static final String STATUS_SENT = "sent";
        public static final String STATUS_FAILED = "failed";
        public static final String STATUS_RECEIVED = "received";

        public String id = UUID.randomUUID().toString();
        public String peerEmail = "";
        public String fromEmail = "";
        public String toEmail = "";
        public String body = "";
        public long timestamp = System.currentTimeMillis();
        public boolean outgoing = false;
        public String status = STATUS_SENDING;
        public String via = ""; // udp | relay | node | mail | sync
        public boolean read = true;
        public String error = "";
        /** Signature verification outcome. Mail with a bad/missing signature is
         *  accepted but flagged (verified=false + verifyNote), never dropped. */
        public boolean verified = true;
        public String verifyNote = "";
        public int retryCount = 0;
        public long nextRetryAt = 0;

        public Map<String, Object> toJson() {
            Map<String, Object> m = new LinkedHashMap<String, Object>();
            m.put("id", id);
            m.put("peerEmail", peerEmail);
            m.put("fromEmail", fromEmail);
            m.put("toEmail", toEmail);
            m.put("body", body);
            m.put("timestamp", timestamp);
            m.put("outgoing", outgoing);
            m.put("status", status);
            m.put("via", via);
            m.put("read", read);
            m.put("error", error);
            m.put("verified", verified);
            m.put("verifyNote", verifyNote);
            m.put("retryCount", retryCount);
            m.put("nextRetryAt", nextRetryAt);
            return m;
        }

        public static Message fromJson(Map<String, Object> m) {
            Message x = new Message();
            x.id = Json.str(m, "id", x.id);
            x.peerEmail = Json.str(m, "peerEmail", "");
            x.fromEmail = Json.str(m, "fromEmail", "");
            x.toEmail = Json.str(m, "toEmail", "");
            x.body = Json.str(m, "body", "");
            x.timestamp = Json.lng(m, "timestamp", 0);
            x.outgoing = Json.bool(m, "outgoing", false);
            x.status = Json.str(m, "status", STATUS_RECEIVED);
            x.via = Json.str(m, "via", "");
            x.read = Json.bool(m, "read", true);
            x.error = Json.str(m, "error", "");
            x.verified = Json.bool(m, "verified", true);
            x.verifyNote = Json.str(m, "verifyNote", "");
            x.retryCount = (int) Json.lng(m, "retryCount", 0);
            x.nextRetryAt = Json.lng(m, "nextRetryAt", 0);
            return x;
        }
    }

    public static class Peer {
        public String email = "";
        public String nickname = "";
        public String host = "";
        public int port = 39210;
        public String publicKey = "";
        public long lastSeen = 0;
        public boolean manual = false;

        public Map<String, Object> toJson() {
            Map<String, Object> m = new LinkedHashMap<String, Object>();
            m.put("email", email);
            m.put("nickname", nickname);
            m.put("host", host);
            m.put("port", port);
            m.put("publicKey", publicKey);
            m.put("lastSeen", lastSeen);
            m.put("manual", manual);
            return m;
        }

        public static Peer fromJson(Map<String, Object> m) {
            Peer p = new Peer();
            p.email = Json.str(m, "email", "");
            p.nickname = Json.str(m, "nickname", "");
            p.host = Json.str(m, "host", "");
            p.port = (int) Json.lng(m, "port", 39210);
            p.publicKey = Json.str(m, "publicKey", "");
            p.lastSeen = Json.lng(m, "lastSeen", 0);
            p.manual = Json.bool(m, "manual", false);
            return p;
        }
    }

    /** One of my own devices, learned through Sync. */
    public static class Device {
        public String deviceId = "";
        public String name = "";
        public String platform = "";
        public long lastSeen = 0;

        public Map<String, Object> toJson() {
            Map<String, Object> m = new LinkedHashMap<String, Object>();
            m.put("deviceId", deviceId);
            m.put("name", name);
            m.put("platform", platform);
            m.put("lastSeen", lastSeen);
            return m;
        }

        public static Device fromJson(Map<String, Object> m) {
            Device d = new Device();
            d.deviceId = Json.str(m, "deviceId", "");
            d.name = Json.str(m, "name", "");
            d.platform = Json.str(m, "platform", "");
            d.lastSeen = Json.lng(m, "lastSeen", 0);
            return d;
        }
    }
}
