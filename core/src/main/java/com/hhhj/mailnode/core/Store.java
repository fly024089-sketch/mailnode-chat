package com.hhhj.mailnode.core;

import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.io.IOException;
import java.nio.charset.Charset;
import java.util.ArrayList;
import java.util.Collections;
import java.util.Comparator;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;

/**
 * Local JSON store: account, contacts, messages, peers, identity keys,
 * settings, sync state, devices and a bounded diagnostic log.
 *
 * NOTE: the mailbox password / authorization code is only *obfuscated*
 * (XOR + Base64) so it is not plainly readable in the file. This is NOT
 * encryption. Use a revocable authorization code / app password, and log
 * out to wipe it.
 */
public class Store {
    private static final Charset UTF8 = Charset.forName("UTF-8");
    private final File file;

    public Models.Account account; // null when logged out
    public final Map<String, Models.Contact> contacts = new LinkedHashMap<String, Models.Contact>();
    public final List<Models.Message> messages = new ArrayList<Models.Message>();
    public final Map<String, Models.Peer> peers = new LinkedHashMap<String, Models.Peer>();
    public final Map<String, Models.Device> devices = new LinkedHashMap<String, Models.Device>();
    public long lastUid = 0;
    public long inboxUidValidity = 0;
    public String privateKeyB64 = "";
    public String publicKeyB64 = "";

    // ---- settings ----
    public int pollSeconds = 30;
    public boolean nodeEnabled = true;        // LAN node server + discovery
    public boolean publicNodeEnabled = true;  // MQTT presence/relay + UDP hole punch
    public boolean backgroundNotify = true;
    public boolean notifyEnabled = true;
    public int nodePort = 39210;
    public int discoveryPort = 39211;
    public int udpPort = 39212;
    /** MQTT brokers, each "host:port:tls" or "host:port:plain". Single-cluster
     *  public brokers by default; users can add their own relay/broker. */
    public final List<String> brokers = new ArrayList<String>();
    public final List<String> stunServers = new ArrayList<String>();
    /** Send-channel priority, comma separated: udp,relay,node,mail */
    public String channelPriority = "udp,relay,node,mail";
    /** Also send an email copy even when direct/relay succeeded (dedupe by id).
     *  Default ON: guarantees delivery even if a direct path silently fails. */
    public boolean alwaysMailCopy = true;

    // ---- sync ----
    public boolean syncEnabled = true;
    public boolean syncViaMail = true;
    public boolean syncViaMqtt = true;
    public String deviceId = "";
    public String deviceName = "";
    public String platform = "";
    public long lastSyncUid = 0;
    public long syncUidValidity = 0;
    public long lastSyncAt = 0;
    public String lastSyncResult = "";
    public long settingsUpdatedAt = 0;
    public long profileUpdatedAt = 0;
    /** Pending sync records (JSON maps) waiting to be pushed. */
    public final List<Map<String, Object>> syncPending = new ArrayList<Map<String, Object>>();
    /** Applied sync record ids (dedupe), bounded. */
    public final List<String> syncApplied = new ArrayList<String>();

    // ---- poll status / diagnostics ----
    public long lastPollAt = 0;
    public long lastPollOkAt = 0;
    public String lastPollError = "";
    public String lastPollStats = "";
    public long junkLastUid = 0;
    public long junkUidValidity = 0;
    public String junkFolder = "";
    public final List<String> logLines = new ArrayList<String>();

    public static final String[] DEFAULT_BROKERS = {
            "broker.hivemq.com:8883:tls",
            "broker.hivemq.com:1883:plain",
            "test.mosquitto.org:8883:tls",
            "test.mosquitto.org:1883:plain",
            "mqtt.eclipseprojects.io:8883:tls",
            "mqtt.eclipseprojects.io:1883:plain"
    };
    public static final String[] DEFAULT_STUN = {
            "stun.l.google.com:19302",
            "stun.cloudflare.com:3478",
            "stun.miwifi.com:3478",
            "stun1.l.google.com:19302"
    };

    public Store(File file) {
        this.file = file;
        load();
        if (brokers.isEmpty()) Collections.addAll(brokers, DEFAULT_BROKERS);
        if (stunServers.isEmpty()) Collections.addAll(stunServers, DEFAULT_STUN);
        if (deviceId.length() == 0) {
            deviceId = UUID.randomUUID().toString();
            save();
        }
    }

    public File file() { return file; }

    // ---- obfuscation (NOT encryption) ----
    private static final byte[] OBF_KEY = "MailNode-obfuscation-only-not-encryption".getBytes(UTF8);

    public static String obfuscate(String plain) {
        if (plain == null || plain.length() == 0) return "";
        byte[] in = plain.getBytes(UTF8);
        byte[] out = new byte[in.length];
        for (int i = 0; i < in.length; i++) out[i] = (byte) (in[i] ^ OBF_KEY[i % OBF_KEY.length]);
        return "obf1:" + java.util.Base64.getEncoder().encodeToString(out);
    }

    public static String deobfuscate(String stored) {
        if (stored == null || stored.length() == 0) return "";
        if (!stored.startsWith("obf1:")) return stored;
        try {
            byte[] in = java.util.Base64.getDecoder().decode(stored.substring(5));
            byte[] out = new byte[in.length];
            for (int i = 0; i < in.length; i++) out[i] = (byte) (in[i] ^ OBF_KEY[i % OBF_KEY.length]);
            return new String(out, UTF8);
        } catch (Exception e) {
            return "";
        }
    }

    @SuppressWarnings("unchecked")
    public synchronized void load() {
        if (!file.exists()) return;
        try {
            byte[] data = readAll(file);
            Map<String, Object> root = Json.parseObject(new String(data, UTF8));
            Object acc = root.get("account");
            if (acc instanceof Map) account = Models.Account.fromJson((Map<String, Object>) acc);
            Object cs = root.get("contacts");
            if (cs instanceof List) {
                for (Object o : (List<Object>) cs) {
                    if (o instanceof Map) {
                        Models.Contact c = Models.Contact.fromJson((Map<String, Object>) o);
                        if (c.email.length() > 0) contacts.put(c.email.toLowerCase(), c);
                    }
                }
            }
            Object ms = root.get("messages");
            if (ms instanceof List) {
                for (Object o : (List<Object>) ms) {
                    if (o instanceof Map) messages.add(Models.Message.fromJson((Map<String, Object>) o));
                }
            }
            Object ps = root.get("peers");
            if (ps instanceof List) {
                for (Object o : (List<Object>) ps) {
                    if (o instanceof Map) {
                        Models.Peer p = Models.Peer.fromJson((Map<String, Object>) o);
                        if (p.email.length() > 0) peers.put(p.email.toLowerCase(), p);
                    }
                }
            }
            Object ds = root.get("devices");
            if (ds instanceof List) {
                for (Object o : (List<Object>) ds) {
                    if (o instanceof Map) {
                        Models.Device d = Models.Device.fromJson((Map<String, Object>) o);
                        if (d.deviceId.length() > 0) devices.put(d.deviceId, d);
                    }
                }
            }
            lastUid = Json.lng(root, "lastUid", 0);
            inboxUidValidity = Json.lng(root, "inboxUidValidity", 0);
            privateKeyB64 = Json.str(root, "privateKeyB64", "");
            publicKeyB64 = Json.str(root, "publicKeyB64", "");
            pollSeconds = (int) Json.lng(root, "pollSeconds", 30);
            nodeEnabled = Json.bool(root, "nodeEnabled", true);
            publicNodeEnabled = Json.bool(root, "publicNodeEnabled", true);
            backgroundNotify = Json.bool(root, "backgroundNotify", true);
            nodePort = (int) Json.lng(root, "nodePort", 39210);
            discoveryPort = (int) Json.lng(root, "discoveryPort", 39211);
            udpPort = (int) Json.lng(root, "udpPort", 39212);
            loadStringList(root, "brokers", brokers);
            loadStringList(root, "stunServers", stunServers);
            channelPriority = Json.str(root, "channelPriority", "udp,relay,node,mail");
            alwaysMailCopy = Json.bool(root, "alwaysMailCopy", true);
            syncEnabled = Json.bool(root, "syncEnabled", true);
            syncViaMail = Json.bool(root, "syncViaMail", true);
            syncViaMqtt = Json.bool(root, "syncViaMqtt", true);
            deviceId = Json.str(root, "deviceId", "");
            deviceName = Json.str(root, "deviceName", "");
            platform = Json.str(root, "platform", "");
            lastSyncUid = Json.lng(root, "lastSyncUid", 0);
            syncUidValidity = Json.lng(root, "syncUidValidity", 0);
            lastSyncAt = Json.lng(root, "lastSyncAt", 0);
            lastSyncResult = Json.str(root, "lastSyncResult", "");
            settingsUpdatedAt = Json.lng(root, "settingsUpdatedAt", 0);
            profileUpdatedAt = Json.lng(root, "profileUpdatedAt", 0);
            Object pend = root.get("syncPending");
            if (pend instanceof List) {
                for (Object o : (List<Object>) pend) {
                    if (o instanceof Map) syncPending.add((Map<String, Object>) o);
                }
            }
            loadStringList(root, "syncApplied", syncApplied);
            lastPollAt = Json.lng(root, "lastPollAt", 0);
            lastPollOkAt = Json.lng(root, "lastPollOkAt", 0);
            lastPollError = Json.str(root, "lastPollError", "");
            lastPollStats = Json.str(root, "lastPollStats", "");
            junkLastUid = Json.lng(root, "junkLastUid", 0);
            junkUidValidity = Json.lng(root, "junkUidValidity", 0);
            junkFolder = Json.str(root, "junkFolder", "");
            loadStringList(root, "logLines", logLines);
        } catch (Exception ignored) {
            // Corrupt store: start fresh rather than crash; original file is left
            // on disk until the next save.
        }
    }

    @SuppressWarnings("unchecked")
    private static void loadStringList(Map<String, Object> root, String key, List<String> out) {
        Object v = root.get(key);
        if (v instanceof List) {
            out.clear();
            for (Object o : (List<Object>) v) if (o != null) out.add(String.valueOf(o));
        }
    }

    public synchronized void save() {
        try {
            Map<String, Object> root = toJson(true);
            byte[] data = Json.stringify(root).getBytes(UTF8);
            File parent = file.getParentFile();
            if (parent != null && !parent.exists()) parent.mkdirs();
            File tmp = new File(file.getPath() + ".tmp");
            FileOutputStream fos = new FileOutputStream(tmp);
            try { fos.write(data); } finally { fos.close(); }
            if (!tmp.renameTo(file)) {
                FileOutputStream out = new FileOutputStream(file);
                try { out.write(data); } finally { out.close(); }
                tmp.delete();
            }
        } catch (IOException ignored) {
        }
    }

    public synchronized Map<String, Object> toJson(boolean includePassword) {
        Map<String, Object> root = new LinkedHashMap<String, Object>();
        root.put("version", 2);
        if (account != null) root.put("account", account.toJson(includePassword));
        List<Object> cs = new ArrayList<Object>();
        for (Models.Contact c : contacts.values()) cs.add(c.toJson());
        root.put("contacts", cs);
        List<Object> ms = new ArrayList<Object>();
        for (Models.Message m : messages) ms.add(m.toJson());
        root.put("messages", ms);
        List<Object> ps = new ArrayList<Object>();
        for (Models.Peer p : peers.values()) ps.add(p.toJson());
        root.put("peers", ps);
        List<Object> ds = new ArrayList<Object>();
        for (Models.Device d : devices.values()) ds.add(d.toJson());
        root.put("devices", ds);
        root.put("lastUid", lastUid);
        root.put("inboxUidValidity", inboxUidValidity);
        if (includePassword) {
            root.put("privateKeyB64", privateKeyB64);
            root.put("publicKeyB64", publicKeyB64);
        }
        root.put("pollSeconds", pollSeconds);
        root.put("nodeEnabled", nodeEnabled);
        root.put("publicNodeEnabled", publicNodeEnabled);
        root.put("backgroundNotify", backgroundNotify);
        root.put("notifyEnabled", notifyEnabled);
        root.put("nodePort", nodePort);
        root.put("discoveryPort", discoveryPort);
        root.put("udpPort", udpPort);
        root.put("brokers", new ArrayList<String>(brokers));
        root.put("stunServers", new ArrayList<String>(stunServers));
        root.put("channelPriority", channelPriority);
        root.put("alwaysMailCopy", alwaysMailCopy);
        root.put("syncEnabled", syncEnabled);
        root.put("syncViaMail", syncViaMail);
        root.put("syncViaMqtt", syncViaMqtt);
        root.put("deviceId", deviceId);
        root.put("deviceName", deviceName);
        root.put("platform", platform);
        root.put("lastSyncUid", lastSyncUid);
        root.put("syncUidValidity", syncUidValidity);
        root.put("lastSyncAt", lastSyncAt);
        root.put("lastSyncResult", lastSyncResult);
        root.put("settingsUpdatedAt", settingsUpdatedAt);
        root.put("profileUpdatedAt", profileUpdatedAt);
        root.put("syncPending", new ArrayList<Map<String, Object>>(syncPending));
        root.put("syncApplied", new ArrayList<String>(syncApplied));
        root.put("lastPollAt", lastPollAt);
        root.put("lastPollOkAt", lastPollOkAt);
        root.put("lastPollError", lastPollError);
        root.put("lastPollStats", lastPollStats);
        root.put("junkLastUid", junkLastUid);
        root.put("junkUidValidity", junkUidValidity);
        root.put("junkFolder", junkFolder);
        root.put("logLines", new ArrayList<String>(logLines));
        return root;
    }

    /** Backup export: everything except password and private key. */
    public synchronized String exportBackup() {
        Map<String, Object> root = toJson(false);
        root.put("mailnodeBackup", 1);
        root.put("exportedAt", System.currentTimeMillis());
        return Json.stringify(root);
    }

    /** Merge a backup: messages/contacts/devices by id/email (newer wins). */
    @SuppressWarnings("unchecked")
    public synchronized String importBackup(String json) {
        Map<String, Object> root = Json.parseObject(json);
        int msgAdded = 0, contactAdded = 0;
        Object ms = root.get("messages");
        if (ms instanceof List) {
            for (Object o : (List<Object>) ms) {
                if (o instanceof Map) {
                    Models.Message m = Models.Message.fromJson((Map<String, Object>) o);
                    if (m.id.length() > 0 && !hasMessage(m.id)) {
                        messages.add(m);
                        ensureContact(m.peerEmail, "");
                        msgAdded++;
                    }
                }
            }
        }
        Object cs = root.get("contacts");
        if (cs instanceof List) {
            for (Object o : (List<Object>) cs) {
                if (o instanceof Map) {
                    Models.Contact c = Models.Contact.fromJson((Map<String, Object>) o);
                    if (c.email.length() == 0) continue;
                    Models.Contact existing = contacts.get(c.email.toLowerCase());
                    if (existing == null) {
                        contacts.put(c.email.toLowerCase(), c);
                        contactAdded++;
                    } else if (c.updatedAt > existing.updatedAt) {
                        if (c.nickname.length() > 0) existing.nickname = c.nickname;
                        if (existing.publicKey.length() == 0) {
                            existing.publicKey = c.publicKey;
                            existing.keyPinned = c.keyPinned;
                        }
                        existing.updatedAt = c.updatedAt;
                    }
                }
            }
        }
        save();
        return "导入完成：新增消息 " + msgAdded + " 条、联系人 " + contactAdded + " 个";
    }

    public synchronized long storageBytes() {
        return file.exists() ? file.length() : 0;
    }

    /** Clear caches that can be rebuilt: discovered peers, presence, log. */
    public synchronized void clearCache() {
        List<String> manual = new ArrayList<String>();
        for (Models.Peer p : peers.values()) if (p.manual) manual.add(p.email);
        peers.keySet().retainAll(manual);
        for (Models.Contact c : contacts.values()) {
            c.onlineUntil = 0;
            c.udpHost = "";
            c.udpPort = 0;
        }
        logLines.clear();
        save();
    }

    public synchronized void addLog(String line) {
        String stamp = new java.text.SimpleDateFormat("MM-dd HH:mm:ss")
                .format(new java.util.Date());
        logLines.add(stamp + " " + line);
        while (logLines.size() > 200) logLines.remove(0);
    }

    public synchronized String logText() {
        StringBuilder sb = new StringBuilder();
        for (String l : logLines) sb.append(l).append('\n');
        return sb.toString();
    }

    private static byte[] readAll(File f) throws IOException {
        FileInputStream in = new FileInputStream(f);
        try {
            java.io.ByteArrayOutputStream bos = new java.io.ByteArrayOutputStream();
            byte[] buf = new byte[8192];
            int n;
            while ((n = in.read(buf)) > 0) bos.write(buf, 0, n);
            return bos.toByteArray();
        } finally {
            in.close();
        }
    }

    // ---- messages / contacts helpers ----

    public synchronized boolean hasMessage(String id) {
        for (Models.Message m : messages) if (m.id.equals(id)) return true;
        return false;
    }

    public synchronized Models.Message messageById(String id) {
        for (Models.Message m : messages) if (m.id.equals(id)) return m;
        return null;
    }

    /** Adds message if id not present. Returns true if added. */
    public synchronized boolean addMessage(Models.Message m) {
        if (hasMessage(m.id)) return false;
        messages.add(m);
        Models.Contact c = ensureContact(m.peerEmail, "");
        if (m.timestamp > c.lastTime) c.lastTime = m.timestamp;
        save();
        return true;
    }

    public synchronized Models.Contact ensureContact(String email, String nickname) {
        String key = email == null ? "" : email.trim().toLowerCase();
        Models.Contact c = contacts.get(key);
        if (c == null) {
            c = new Models.Contact();
            c.email = key;
            c.nickname = nickname == null ? "" : nickname;
            c.updatedAt = System.currentTimeMillis();
            contacts.put(key, c);
        } else if (nickname != null && nickname.length() > 0
                && (c.nickname == null || c.nickname.length() == 0)) {
            c.nickname = nickname;
        }
        return c;
    }

    public synchronized List<Models.Message> messagesFor(String peerEmail) {
        String key = peerEmail == null ? "" : peerEmail.toLowerCase();
        List<Models.Message> out = new ArrayList<Models.Message>();
        for (Models.Message m : messages) {
            if (key.equals(m.peerEmail.toLowerCase())) out.add(m);
        }
        Collections.sort(out, new Comparator<Models.Message>() {
            public int compare(Models.Message a, Models.Message b) {
                return Long.compare(a.timestamp, b.timestamp);
            }
        });
        return out;
    }

    public synchronized Models.Message lastMessageFor(String peerEmail) {
        List<Models.Message> list = messagesFor(peerEmail);
        return list.isEmpty() ? null : list.get(list.size() - 1);
    }

    public synchronized int unreadFor(String peerEmail) {
        String key = peerEmail == null ? "" : peerEmail.toLowerCase();
        int n = 0;
        for (Models.Message m : messages) {
            if (!m.outgoing && !m.read && key.equals(m.peerEmail.toLowerCase())) n++;
        }
        return n;
    }

    public synchronized void markRead(String peerEmail) {
        String key = peerEmail == null ? "" : peerEmail.toLowerCase();
        boolean changed = false;
        for (Models.Message m : messages) {
            if (!m.read && key.equals(m.peerEmail.toLowerCase())) { m.read = true; changed = true; }
        }
        if (changed) save();
    }

    public synchronized List<Models.Contact> sortedContacts() {
        List<Models.Contact> out = new ArrayList<Models.Contact>(contacts.values());
        Collections.sort(out, new Comparator<Models.Contact>() {
            public int compare(Models.Contact a, Models.Contact b) {
                return Long.compare(b.lastTime, a.lastTime);
            }
        });
        return out;
    }

    public synchronized Set<String> messageIds() {
        Set<String> s = new HashSet<String>();
        for (Models.Message m : messages) s.add(m.id);
        return s;
    }

    public synchronized List<Models.Message> failedOutboxDue(long now) {
        List<Models.Message> out = new ArrayList<Models.Message>();
        for (Models.Message m : messages) {
            if (m.outgoing && Models.Message.STATUS_FAILED.equals(m.status)
                    && m.nextRetryAt > 0 && m.nextRetryAt <= now) out.add(m);
        }
        return out;
    }

    /** Logout: wipe account + password. Keeps contacts/messages unless wipeAll. */
    public synchronized void logout(boolean wipeAll) {
        account = null;
        lastUid = 0;
        inboxUidValidity = 0;
        lastSyncUid = 0;
        syncUidValidity = 0;
        if (wipeAll) {
            contacts.clear();
            messages.clear();
            peers.clear();
            devices.clear();
            syncPending.clear();
            syncApplied.clear();
            privateKeyB64 = "";
            publicKeyB64 = "";
        }
        save();
    }
}
