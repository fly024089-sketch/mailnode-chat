package com.hhhj.mailnode.core;

import java.io.File;
import java.nio.charset.Charset;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

/**
 * MailNode engine shared by Android and desktop (v1.1).
 *
 * No official server. Delivery channels, in configurable priority order:
 *  1. udp   — public-internet hole-punch direct to the peer node
 *             (STUN-mapped candidates exchanged via presence).
 *  2. relay — MQTT relay (public single-cluster broker by default, or a
 *             self-hosted broker/relay): presence + end-to-end encrypted,
 *             signed envelopes. The broker only sees ciphertext.
 *  3. node  — LAN / manual node HTTP direct (receipt id verified).
 *  4. mail  — real email (SMTP send / IMAP receive) as store-and-forward.
 * By default an email copy is also sent after direct/relay success
 * (alwaysMailCopy) and de-duplicated by message id on receipt.
 *
 * Sync: multi-device records over the IMAP MailNodeSync folder (fallback:
 * sync mail to self in INBOX) and an encrypted MQTT sync topic; plus
 * anti-entropy message-id exchange with contact nodes.
 */
public class MailNodeEngine {
    public static final String VERSION = "1.1";
    public static final String SYNC_FOLDER = "MailNodeSync";
    private static final Charset UTF8 = Charset.forName("UTF-8");

    public interface Listener {
        void onMessagesChanged();
        void onPeersChanged();
        void onNewIncoming(Models.Message message);
        void onStatus(String status);
    }

    private final Store store;
    private final CryptoIdentity identity;
    private final ExecutorService io = Executors.newCachedThreadPool();
    private NodeServer nodeServer;
    private Discovery discovery;
    private UdpDirect udpDirect;
    private MqttClient mqtt;
    private Thread mqttThread;
    private volatile boolean mqttWanted = false;
    private volatile String mqttStatus = "未连接";
    private volatile String publicAddress = "";
    private volatile String natHint = "";
    private Listener listener;
    private volatile boolean polling = false;
    private MailTransport.Factory transportFactory;
    private MqttClient.TransportFactory mqttFactory;
    private UdpDirect.Transport udpTransportOverride;

    public void setMailTransportFactory(MailTransport.Factory factory) {
        this.transportFactory = factory;
    }
    public void setMqttTransportFactory(MqttClient.TransportFactory factory) {
        this.mqttFactory = factory;
    }
    public void setUdpTransport(UdpDirect.Transport transport) {
        this.udpTransportOverride = transport;
    }

    public MailNodeEngine(File storeFile) {
        this.store = new Store(storeFile);
        this.identity = CryptoIdentity.loadOrCreate(store);
    }

    public Store store() { return store; }
    public CryptoIdentity identity() { return identity; }
    public void setListener(Listener l) { this.listener = l; }

    private void notifyMessages() { if (listener != null) listener.onMessagesChanged(); }
    private void notifyPeers() { if (listener != null) listener.onPeersChanged(); }
    private void status(String s) { if (listener != null) listener.onStatus(s); }

    public void log(String line) {
        synchronized (store) {
            store.addLog(line);
            store.save();
        }
    }

    public boolean isLoggedIn() {
        return store.account != null && store.account.email.length() > 0;
    }

    public String myEmail() {
        return store.account == null ? "" : store.account.email.toLowerCase();
    }

    public String myNickname() {
        if (store.account != null && store.account.nickname.length() > 0) {
            return store.account.nickname;
        }
        return myEmail();
    }

    public void setPlatform(String platform, String deviceName) {
        synchronized (store) {
            store.platform = platform;
            if (deviceName != null && deviceName.length() > 0
                    && store.deviceName.length() == 0) {
                store.deviceName = deviceName;
            }
            store.save();
        }
    }

    // ---- login ----

    public static class LoginResult {
        public boolean ok;
        public String error = "";
        public String warning = "";
        public int inboxCount = -1;
        public String imapEndpoint = "";
        public String smtpEndpoint = "";
    }

    /** Heuristic: QQ authorization codes are 16 letters; warn otherwise. */
    public static String credentialWarning(Models.Account account) {
        if (ImapClient.isQqDomain(account.email)) {
            String p = account.password == null ? "" : account.password.trim();
            boolean lettersOnly = p.matches("[A-Za-z]+");
            if (p.length() != 16 || !lettersOnly) {
                return "提示：QQ 授权码通常是 16 位字母。你填的内容不像授权码，"
                        + "如果填的是 QQ 密码会登录失败。请到 mail.qq.com → 设置 → 账户 → "
                        + "开启 IMAP/SMTP 服务并生成授权码后填写。";
            }
        }
        return "";
    }

    public LoginResult testLogin(Models.Account account) {
        LoginResult r = new LoginResult();
        r.warning = credentialWarning(account);
        try {
            ImapClient imap = new ImapClient(account, 30000, transportFactory);
            r.inboxCount = imap.testLogin();
            r.imapEndpoint = imap.usedEndpoint;
            account.imapWorking = imap.usedEndpoint;
        } catch (Exception e) {
            r.ok = false;
            r.error = "IMAP 收信登录失败：" + friendly(e) + qqAdvice(account, e);
            return r;
        }
        try {
            SmtpClient smtp = new SmtpClient(account, 20000, transportFactory);
            smtp.testAuth();
            r.smtpEndpoint = smtp.usedEndpoint;
            account.smtpWorking = smtp.usedEndpoint;
        } catch (Exception e) {
            r.ok = false;
            r.error = "SMTP 发信登录失败：" + friendly(e) + qqAdvice(account, e);
            return r;
        }
        r.ok = true;
        return r;
    }

    /** Chinese remediation steps for common QQ failures, with raw error kept. */
    public static String qqAdvice(Models.Account account, Exception e) {
        if (account == null || !ImapClient.isQqDomain(account.email)) return "";
        String m = String.valueOf(e.getMessage());
        StringBuilder sb = new StringBuilder();
        sb.append("\nQQ 邮箱排查：① 电脑打开 mail.qq.com → 设置 → 账户 → "
                + "POP3/IMAP/SMTP 服务，确认「IMAP/SMTP服务」已开启；"
                + "② 密码处必须填开启服务时生成的 16 位授权码，不是 QQ 密码，"
                + "授权码忘了就关闭再重新开启生成新的；"
                + "③ 服务器 imap.qq.com:993、smtp.qq.com:465（SSL），"
                + "本软件失败会自动回退 587/143。");
        if (m.contains("Unsafe") || m.contains("unsafe")) {
            sb.append("\n服务器提示 Unsafe Login：通常是 IMAP 服务未开启或授权码失效，"
                    + "请按上面步骤重新生成授权码。");
        }
        if (m.contains("535") || m.toLowerCase().contains("auth")) {
            sb.append("\n服务器拒绝认证：多半是授权码错误/已失效，或填了 QQ 主密码。");
        }
        return sb.toString();
    }

    static String friendly(Exception e) {
        String m = e.getMessage();
        if (m == null || m.length() == 0) m = e.getClass().getSimpleName();
        if (e instanceof java.net.UnknownHostException) {
            return "找不到服务器域名（" + m + "），请检查服务器地址与网络/DNS";
        }
        if (e instanceof java.net.ConnectException) {
            return "连接被拒绝（" + m + "），请检查服务器地址、端口与网络"
                    + "（如在用 Clash 等代理，确认邮箱域名走直连或代理可用）";
        }
        if (e instanceof java.net.SocketTimeoutException) {
            return "连接超时，请检查网络；如在用 Clash 等代理，"
                    + "确认 imap/smtp 域名没有被代理规则拦截";
        }
        if (e instanceof javax.net.ssl.SSLException) {
            return "SSL 握手失败（" + m + "），请检查端口与加密方式（SSL/STARTTLS）";
        }
        return m;
    }

    public synchronized void completeLogin(Models.Account account) {
        boolean sameUser = account.email.equalsIgnoreCase(myEmail());
        store.account = account;
        if (!sameUser) {
            store.lastUid = 0;
            store.inboxUidValidity = 0;
            store.lastSyncUid = 0;
            store.syncUidValidity = 0;
            store.junkLastUid = 0;
            store.junkUidValidity = 0;
        }
        store.save();
        log("登录成功 " + account.email
                + " IMAP=" + account.imapWorking + " SMTP=" + account.smtpWorking);
        startNodeServices();
        io.execute(new Runnable() {
            public void run() {
                try { pollInbox(); } catch (Exception ignored) {}
                try { syncNow(); } catch (Exception ignored) {}
            }
        });
    }

    public synchronized void logout(boolean wipeAll) {
        stopNodeServices();
        store.logout(wipeAll);
    }

    // ---- node services (LAN + public) ----

    public synchronized void startNodeServices() {
        if (!isLoggedIn()) return;
        if (store.nodeEnabled && nodeServer == null) {
            nodeServer = new NodeServer(store.nodePort, new NodeServer.Handler() {
                public Map<String, Object> info() { return nodeInfo(); }
                public String onMessage(Map<String, Object> msg, String remoteHost) {
                    return receiveEnvelope(msg, Models.VIA_NODE);
                }
                public String onSync(Map<String, Object> msg, String remoteHost) {
                    return receiveEnvelope(msg, Models.VIA_NODE);
                }
            });
            try {
                nodeServer.start();
            } catch (Exception e) {
                status("节点服务器启动失败（端口 " + store.nodePort + " 可能被占用）："
                        + e.getMessage());
                nodeServer = null;
            }
        }
        if (store.nodeEnabled && discovery == null) {
            discovery = new Discovery(store.discoveryPort, new Discovery.Listener() {
                public void onPeerSeen(Models.Peer peer) { onPeerDiscovered(peer); }
                public Map<String, Object> announceInfo() { return nodeInfo(); }
            });
            discovery.start();
        }
        if (store.publicNodeEnabled) {
            startUdpDirect();
            startMqtt();
        }
    }

    public synchronized void stopNodeServices() {
        if (nodeServer != null) { nodeServer.stop(); nodeServer = null; }
        if (discovery != null) { discovery.stop(); discovery = null; }
        if (udpDirect != null) { udpDirect.stop(); udpDirect = null; }
        stopMqtt();
    }

    public synchronized void restartNodeServices() {
        stopNodeServices();
        startNodeServices();
    }

    public boolean isNodeRunning() {
        return nodeServer != null && nodeServer.isRunning();
    }

    public int nodePort() {
        return nodeServer != null ? nodeServer.port() : store.nodePort;
    }

    public String mqttStatus() { return mqttStatus; }
    public boolean isMqttConnected() { return mqtt != null && mqtt.isConnected(); }
    public String publicAddress() { return publicAddress; }
    public String natHint() { return natHint; }

    public Map<String, Object> nodeInfo() {
        Map<String, Object> m = new LinkedHashMap<String, Object>();
        m.put("app", "MailNode");
        m.put("version", VERSION);
        m.put("email", myEmail());
        m.put("nickname", myNickname());
        m.put("publicKey", identity.publicKeyB64);
        m.put("port", nodePort());
        m.put("deviceId", store.deviceId);
        m.put("deviceName", store.deviceName);
        m.put("platform", store.platform);
        return m;
    }

    public String nodeCard() {
        List<String> addrs = Discovery.localAddresses();
        String host = addrs.isEmpty() ? "127.0.0.1" : addrs.get(0);
        return "mailnode://" + myEmail() + "@" + host + ":" + nodePort()
                + "?key=" + identity.publicKeyB64;
    }

    private void onPeerDiscovered(Models.Peer peer) {
        if (peer.email.equals(myEmail())) return;
        synchronized (store) {
            Models.Peer existing = store.peers.get(peer.email);
            if (existing != null && existing.manual) {
                existing.lastSeen = peer.lastSeen;
            } else {
                store.peers.put(peer.email, peer);
            }
            Models.Contact c = store.ensureContact(peer.email, peer.nickname);
            c.lanHost = peer.host;
            c.nodePort = peer.port;
            c.onlineUntil = System.currentTimeMillis() + 90000;
            c.lastOnline = System.currentTimeMillis();
            if (c.publicKey.length() == 0 && peer.publicKey.length() > 0) {
                c.publicKey = peer.publicKey;
                c.keyPinned = true;
            }
            store.save();
        }
        notifyPeers();
    }

    public List<Models.Peer> onlinePeers() {
        long now = System.currentTimeMillis();
        List<Models.Peer> out = new ArrayList<Models.Peer>();
        synchronized (store) {
            for (Models.Peer p : store.peers.values()) {
                if (p.manual || now - p.lastSeen < 60000) out.add(p);
            }
        }
        return out;
    }

    public boolean isPeerOnline(String email) {
        synchronized (store) {
            Models.Contact c = store.contacts.get(email.toLowerCase());
            if (c != null && c.isOnline()) return true;
            Models.Peer p = store.peers.get(email.toLowerCase());
            return p != null && (p.manual
                    || System.currentTimeMillis() - p.lastSeen < 60000);
        }
    }

    /** Human channel status for a contact. */
    public String channelStatus(String email) {
        synchronized (store) {
            Models.Contact c = store.contacts.get(email.toLowerCase());
            if (c != null && c.isOnline() && c.udpHost.length() > 0) {
                return "公网在线，可直连/中继";
            }
            if (c != null && c.isOnline()) return "公网在线（中继）";
            Models.Peer p = store.peers.get(email.toLowerCase());
            if (p != null && (p.manual
                    || System.currentTimeMillis() - p.lastSeen < 60000)) {
                return "局域网节点在线";
            }
            if (c != null && c.lastOnline > 0) {
                return "离线（最后在线 " + formatAgo(c.lastOnline) + "），邮箱投递";
            }
            return "未发现节点，邮箱投递";
        }
    }

    public static String formatAgo(long ts) {
        long diff = System.currentTimeMillis() - ts;
        if (diff < 60000) return "刚刚";
        if (diff < 3600000) return (diff / 60000) + " 分钟前";
        if (diff < 86400000) return (diff / 3600000) + " 小时前";
        return new java.text.SimpleDateFormat("MM-dd HH:mm").format(new java.util.Date(ts));
    }

    public Models.Peer addManualPeer(String host, int port) throws Exception {
        Map<String, Object> info = NodeServer.fetchInfo(host, port, 4000);
        if (info == null) {
            throw new Exception("连接不到 " + host + ":" + port
                    + "，请确认对方已打开邮聊、同一局域网或已做端口转发");
        }
        Models.Peer p = new Models.Peer();
        p.email = Json.str(info, "email", "").toLowerCase();
        p.nickname = Json.str(info, "nickname", "");
        p.host = host;
        p.port = port;
        p.publicKey = Json.str(info, "publicKey", "");
        p.lastSeen = System.currentTimeMillis();
        p.manual = true;
        if (p.email.length() == 0) throw new Exception("对方节点未返回邮箱信息");
        synchronized (store) {
            store.peers.put(p.email, p);
            Models.Contact c = store.ensureContact(p.email, p.nickname);
            c.lanHost = host;
            c.nodePort = port;
            c.onlineUntil = System.currentTimeMillis() + 3600000;
            if (c.publicKey.length() == 0 && p.publicKey.length() > 0) {
                c.publicKey = p.publicKey;
                c.keyPinned = true;
            }
            store.save();
        }
        notifyPeers();
        notifyMessages();
        return p;
    }

    // ---- public node: UDP direct + STUN ----

    private synchronized void startUdpDirect() {
        if (udpDirect != null) return;
        try {
            UdpDirect.Transport transport = udpTransportOverride != null
                    ? udpTransportOverride
                    : UdpDirect.socketTransport(store.udpPort);
            udpDirect = new UdpDirect(transport, new UdpDirect.Listener() {
                public void onEnvelope(String json, String host, int port) {
                    try {
                        receiveEnvelope(Json.parseObject(json), Models.VIA_UDP);
                    } catch (Exception ignored) {}
                }
                public void onProbe(String host, int port) {
                    // Peer is punching towards us; nothing else needed.
                }
            });
            udpDirect.start();
            refreshPublicAddress();
        } catch (Exception e) {
            log("UDP 直连启动失败: " + e.getMessage());
            udpDirect = null;
        }
    }

    /** Learn STUN-mapped public address from the UDP socket; republish presence. */
    public void refreshPublicAddress() {
        io.execute(new Runnable() {
            public void run() {
                if (udpDirect == null) return;
                java.net.DatagramSocket raw = null;
                // STUN must use the same socket for the mapping to be useful;
                // the socket transport exposes it via reflection-free path:
                // we stored it in the transport closure, so query through a
                // dedicated probe only when override transport is absent.
                StunClient.Mapped mapped = null;
                if (udpTransportOverride == null) {
                    mapped = queryStunFromUdpSocket();
                }
                if (mapped != null) {
                    publicAddress = mapped.host + ":" + mapped.port;
                    List<String> locals = Discovery.localAddresses();
                    natHint = locals.contains(mapped.host)
                            ? "公网地址与本机一致（可能有公网 IP），直连成功率较高"
                            : "位于 NAT 后（" + mapped.host + "），已做 UDP 打洞；"
                            + "对称型 NAT 可能打洞失败，会自动走中继/邮箱";
                    log("STUN 公网映射 " + publicAddress + " via " + mapped.server);
                } else {
                    natHint = "STUN 未能获取公网映射（UDP 可能被网络/代理拦截），"
                            + "直连可能不可用，会自动走中继/邮箱";
                }
                publishPresence();
                notifyPeers();
            }
        });
    }

    private StunClient.Mapped queryStunFromUdpSocket() {
        // The production UDP transport wraps a DatagramSocket; access it by
        // re-binding is wrong, so UdpDirect exposes the raw socket when the
        // transport was created by socketTransport (see UdpDirect).
        java.net.DatagramSocket socket = udpDirect == null ? null : udpDirect.rawSocket();
        if (socket == null) return null;
        synchronized (socket) {
            for (String server : new ArrayList<String>(store.stunServers)) {
                StunClient.Mapped m = StunClient.query(socket, server, 2500);
                if (m != null) return m;
            }
        }
        return null;
    }

    // ---- public node: MQTT presence + relay ----

    public static String presenceTopic(String email) {
        return "mailnode/v1/presence/" + CryptoBox.emailHash(email);
    }
    public static String inboxTopic(String email) {
        return "mailnode/v1/inbox/" + CryptoBox.emailHash(email);
    }
    public static String syncTopic(String email) {
        return "mailnode/v1/sync/" + CryptoBox.emailHash(email);
    }

    private synchronized void startMqtt() {
        if (mqttWanted) return;
        mqttWanted = true;
        mqttThread = new Thread(new Runnable() {
            public void run() { mqttLoop(); }
        }, "mailnode-mqtt-manager");
        mqttThread.setDaemon(true);
        mqttThread.start();
    }

    private synchronized void stopMqtt() {
        mqttWanted = false;
        if (mqtt != null) {
            try { publishPresenceOffline(); } catch (Exception ignored) {}
            mqtt.disconnect();
            mqtt = null;
        }
        mqttStatus = "未连接";
    }

    private void mqttLoop() {
        long backoff = 2000;
        while (mqttWanted && isLoggedIn()) {
            boolean connectedOnce = false;
            for (String broker : new ArrayList<String>(store.brokers)) {
                if (!mqttWanted || !isLoggedIn()) return;
                String[] parts = broker.split(":");
                if (parts.length < 2) continue;
                String host = parts[0];
                int port;
                try { port = Integer.parseInt(parts[1]); }
                catch (Exception e) { continue; }
                boolean tls = parts.length < 3 || "tls".equalsIgnoreCase(parts[2]);
                try {
                    mqttStatus = "正在连接中继 " + host + ":" + port + "…";
                    notifyPeers();
                    MqttClient client = new MqttClient(
                            "mailnode-" + CryptoBox.emailHash(myEmail()).substring(0, 16)
                                    + "-" + store.deviceId.substring(0, 8),
                            new MqttClient.Listener() {
                                public void onMessage(String topic, byte[] payload,
                                                      boolean retained) {
                                    onMqttMessage(topic, payload);
                                }
                                public void onDisconnected(String reason) {
                                    mqttStatus = "中继连接断开: " + reason;
                                    log(mqttStatus);
                                    notifyPeers();
                                }
                            }, mqttFactory);
                    byte[] will = presencePayload(false).getBytes(UTF8);
                    client.connect(host, port, tls, presenceTopic(myEmail()), will, 10000);
                    mqtt = client;
                    connectedOnce = true;
                    backoff = 2000;
                    mqttStatus = "已连接中继 " + client.brokerLabel();
                    log(mqttStatus);
                    subscribeAll();
                    publishPresence();
                    notifyPeers();
                    // Stay here while connected; republish presence periodically.
                    long lastPresence = System.currentTimeMillis();
                    while (mqttWanted && client.isConnected()) {
                        Thread.sleep(5000);
                        if (System.currentTimeMillis() - lastPresence > 60000) {
                            publishPresence();
                            lastPresence = System.currentTimeMillis();
                        }
                    }
                    break;
                } catch (Exception e) {
                    mqttStatus = "中继 " + host + ":" + port + " 连接失败: " + e.getMessage();
                    log(mqttStatus);
                    notifyPeers();
                }
            }
            if (!mqttWanted) return;
            try { Thread.sleep(backoff); } catch (InterruptedException e) { return; }
            backoff = Math.min(backoff * 2, 60000);
            if (!connectedOnce) {
                mqttStatus = "中继暂不可用（将自动重试），消息走邮箱";
                notifyPeers();
            }
        }
    }

    private void subscribeAll() {
        if (mqtt == null) return;
        mqtt.subscribe(inboxTopic(myEmail()), 1);
        mqtt.subscribe(syncTopic(myEmail()), 1);
        synchronized (store) {
            for (Models.Contact c : store.contacts.values()) {
                mqtt.subscribe(presenceTopic(c.email), 1);
            }
        }
    }

    public void subscribePresence(String email) {
        if (mqtt != null && mqtt.isConnected()) {
            mqtt.subscribe(presenceTopic(email), 1);
        }
    }

    private String presencePayload(boolean online) {
        Map<String, Object> m = new LinkedHashMap<String, Object>();
        long now = System.currentTimeMillis();
        m.put("type", "presence");
        m.put("email", myEmail());
        m.put("nickname", myNickname());
        m.put("publicKey", identity.publicKeyB64);
        m.put("deviceId", store.deviceId);
        m.put("deviceName", store.deviceName);
        m.put("platform", store.platform);
        m.put("online", online);
        m.put("timestamp", now);
        m.put("expires", now + 150000);
        m.put("version", VERSION);
        if (publicAddress.length() > 0) {
            int colon = publicAddress.lastIndexOf(':');
            m.put("udpHost", publicAddress.substring(0, colon));
            m.put("udpPort", Integer.parseInt(publicAddress.substring(colon + 1)));
        }
        List<String> locals = Discovery.localAddresses();
        if (!locals.isEmpty()) m.put("lanHost", locals.get(0));
        m.put("nodePort", nodePort());
        try {
            m.put("signature", identity.sign(CryptoIdentity.canonicalEnvelope(
                    "presence", store.deviceId, myEmail(), myEmail(), now,
                    online ? "online" : "offline")));
        } catch (Exception ignored) {}
        return Json.stringify(m);
    }

    public void publishPresence() {
        if (mqtt != null && mqtt.isConnected() && isLoggedIn()) {
            mqtt.publish(presenceTopic(myEmail()),
                    presencePayload(true).getBytes(UTF8), 1, true, 5000);
        }
    }

    private void publishPresenceOffline() {
        if (mqtt != null && mqtt.isConnected()) {
            mqtt.publish(presenceTopic(myEmail()),
                    presencePayload(false).getBytes(UTF8), 1, true, 3000);
        }
    }

    private void onMqttMessage(String topic, byte[] payload) {
        try {
            String text = new String(payload, UTF8);
            if (topic.startsWith("mailnode/v1/presence/")) {
                onPresence(Json.parseObject(text));
            } else if (topic.equals(inboxTopic(myEmail()))) {
                receiveEnvelope(Json.parseObject(text), Models.VIA_RELAY);
            } else if (topic.equals(syncTopic(myEmail()))) {
                onSyncMqtt(Json.parseObject(text));
            }
        } catch (Exception e) {
            log("处理中继消息失败: " + e.getMessage());
        }
    }

    private void onPresence(Map<String, Object> m) {
        String email = Json.str(m, "email", "").toLowerCase();
        if (email.length() == 0 || email.equals(myEmail())) return;
        // Only track presence for known contacts (topic hash already scoped).
        Models.Contact contact;
        synchronized (store) { contact = store.contacts.get(email); }
        if (contact == null) return;
        boolean online = Json.bool(m, "online", false);
        long ts = Json.lng(m, "timestamp", 0);
        long expires = Json.lng(m, "expires", 0);
        String pubKey = Json.str(m, "publicKey", "");
        String signature = Json.str(m, "signature", "");
        boolean sigOk = CryptoIdentity.verify(pubKey,
                CryptoIdentity.canonicalEnvelope("presence",
                        Json.str(m, "deviceId", ""), email, email, ts,
                        online ? "online" : "offline"), signature);
        synchronized (store) {
            Models.Contact c = store.ensureContact(email, Json.str(m, "nickname", ""));
            if (!sigOk) {
                c.presenceNote = "在线状态签名无效，已忽略其公钥/地址";
                store.save();
                return;
            }
            if (c.publicKey.length() > 0 && !c.publicKey.equals(pubKey)) {
                c.presenceNote = "对方公钥与已锁定不一致（可能换设备/冒充），未更新";
                store.save();
                notifyPeers();
                return;
            }
            if (c.publicKey.length() == 0 && pubKey.length() > 0) {
                c.publicKey = pubKey;
                c.keyPinned = true;
            }
            c.presenceNote = "";
            if (online && expires > System.currentTimeMillis()) {
                c.onlineUntil = expires;
                c.lastOnline = ts;
                c.udpHost = Json.str(m, "udpHost", "");
                c.udpPort = (int) Json.lng(m, "udpPort", 0);
                c.lanHost = Json.str(m, "lanHost", c.lanHost);
                c.nodePort = (int) Json.lng(m, "nodePort", c.nodePort);
                c.deviceName = Json.str(m, "deviceName", "");
                // Punch towards them so their first message can reach us.
                if (udpDirect != null && c.udpHost.length() > 0 && c.udpPort > 0) {
                    udpDirect.probe(c.udpHost, c.udpPort);
                }
            } else {
                c.onlineUntil = 0;
                if (ts > 0) c.lastOnline = ts;
            }
            store.save();
        }
        notifyPeers();
        notifyMessages();
    }

    // ---- envelopes (relay / udp / node share this) ----

    /**
     * Build a signed envelope. If the recipient key is known and encrypt is
     * true, payload is ECDH+AES-GCM encrypted; signature covers ciphertext.
     */
    public Map<String, Object> buildEnvelope(String type, String id, String toEmail,
                                             Map<String, Object> payload, boolean encrypt)
            throws Exception {
        long now = System.currentTimeMillis();
        Map<String, Object> env = new LinkedHashMap<String, Object>();
        env.put("type", type);
        env.put("id", id);
        env.put("from", myEmail());
        env.put("to", toEmail.toLowerCase());
        env.put("nickname", myNickname());
        env.put("timestamp", now);
        env.put("publicKey", identity.publicKeyB64);
        String payloadJson = Json.stringify(payload);
        String signedPart;
        Models.Contact contact;
        synchronized (store) { contact = store.contacts.get(toEmail.toLowerCase()); }
        if (encrypt && contact != null && contact.publicKey.length() > 0) {
            Map<String, Object> enc = CryptoBox.encryptFor(contact.publicKey, payloadJson);
            env.put("enc", enc);
            signedPart = CryptoBox.sha256Hex(Json.str(enc, "ct", ""));
        } else {
            env.put("payload", payload);
            signedPart = CryptoBox.sha256Hex(payloadJson);
        }
        env.put("signature", identity.sign(CryptoIdentity.canonicalEnvelope(
                type, id, myEmail(), toEmail.toLowerCase(), now, signedPart)));
        return env;
    }

    /**
     * Verify + dispatch an incoming envelope. Strict: bad signature or
     * pinned-key mismatch is rejected (unlike mail, which is flagged).
     * Returns null on accept (incl. duplicates), error string on reject.
     */
    @SuppressWarnings("unchecked")
    public String receiveEnvelope(Map<String, Object> env, String via) {
        String type = Json.str(env, "type", "chat");
        String id = Json.str(env, "id", "");
        String from = Json.str(env, "from", "").toLowerCase();
        String to = Json.str(env, "to", "").toLowerCase();
        String nickname = Json.str(env, "nickname", "");
        String pubKey = Json.str(env, "publicKey", "");
        String signature = Json.str(env, "signature", "");
        long ts = Json.lng(env, "timestamp", System.currentTimeMillis());
        if (id.length() == 0 || from.length() == 0) return "信封字段不完整";
        if (to.length() > 0 && !to.equals(myEmail())) return "收件人不匹配";

        Map<String, Object> payload;
        String signedPart;
        Object encObj = env.get("enc");
        try {
            if (encObj instanceof Map) {
                Map<String, Object> enc = (Map<String, Object>) encObj;
                signedPart = CryptoBox.sha256Hex(Json.str(enc, "ct", ""));
                String error = verifyStrict(from, pubKey, CryptoIdentity.canonicalEnvelope(
                        type, id, from, myEmail(), ts, signedPart), signature);
                if (error != null) return error;
                payload = Json.parseObject(CryptoBox.decryptWith(identity, enc));
            } else {
                Object p = env.get("payload");
                if (p instanceof Map) {
                    payload = (Map<String, Object>) p;
                } else if (env.containsKey("body")) {
                    // v1.0 node message shape.
                    payload = new LinkedHashMap<String, Object>();
                    payload.put("body", Json.str(env, "body", ""));
                    String body = Json.str(env, "body", "");
                    String error = verifyStrict(from, pubKey,
                            CryptoIdentity.canonical(id, from, myEmail(), ts, body), signature);
                    if (error != null) return error;
                    return acceptChat(id, from, nickname, body, ts, via);
                } else {
                    return "信封缺少 payload";
                }
                signedPart = CryptoBox.sha256Hex(Json.stringify(payload));
                String error = verifyStrict(from, pubKey, CryptoIdentity.canonicalEnvelope(
                        type, id, from, myEmail(), ts, signedPart), signature);
                if (error != null) return error;
            }
        } catch (Exception e) {
            return "信封解密/验证失败: " + e.getMessage();
        }

        if ("chat".equals(type)) {
            return acceptChat(id, from, nickname, Json.str(payload, "body", ""), ts, via);
        } else if ("sync-hello".equals(type)) {
            onSyncHello(from, payload, via);
            return null;
        } else if ("sync-request".equals(type)) {
            onSyncRequest(from, payload, via);
            return null;
        } else if ("sync-messages".equals(type)) {
            onSyncMessages(from, payload);
            return null;
        }
        return "未知信封类型 " + type;
    }

    private String acceptChat(String id, String from, String nickname,
                              String body, long ts, String via) {
        if (body.length() == 0) return "消息为空";
        Models.Message m = new Models.Message();
        m.id = id;
        m.peerEmail = from;
        m.fromEmail = from;
        m.toEmail = myEmail();
        m.body = body;
        m.timestamp = ts;
        m.outgoing = false;
        m.status = Models.Message.STATUS_RECEIVED;
        m.via = via;
        m.read = false;
        m.verified = true;
        synchronized (store) {
            store.ensureContact(from, nickname);
            boolean added = store.addMessage(m);
            if (added) {
                queueSyncRecord("message", messageRecordData(m));
                if (listener != null) listener.onNewIncoming(m);
            }
        }
        notifyMessages();
        return null;
    }

    /** Legacy v1.0 entry point kept for compatibility/tests. */
    public String receiveNodeMessage(Map<String, Object> msg, String remoteHost) {
        if (!msg.containsKey("type")) msg.put("type", "chat");
        return receiveEnvelope(msg, Models.VIA_NODE);
    }

    private String verifyStrict(String from, String pubKey, String canonical,
                                String signature) {
        Models.Contact contact;
        synchronized (store) { contact = store.contacts.get(from); }
        String pinned = contact == null ? "" : contact.publicKey;
        if (pinned.length() > 0) {
            if (!pinned.equals(pubKey)) {
                return "发送者公钥与已记录的不一致，已拒绝（可能是冒充）";
            }
            if (!CryptoIdentity.verify(pubKey, canonical, signature)) {
                return "签名验证失败，已拒绝";
            }
            return null;
        }
        if (pubKey.length() == 0 || signature.length() == 0) {
            return "消息缺少签名，已拒绝";
        }
        if (!CryptoIdentity.verify(pubKey, canonical, signature)) {
            return "签名验证失败，已拒绝";
        }
        synchronized (store) {
            Models.Contact c = store.ensureContact(from, "");
            c.publicKey = pubKey;
            c.keyPinned = true;
            store.save();
        }
        subscribePresence(from);
        return null;
    }

    // ---- receiving mail ----

    public static class PollStats {
        public int fetched, added, filtered, unverified, parseFailed, selfSkipped, syncApplied;
        public String strategy = "";
        public String toString() {
            return "策略=" + strategy + " 拉取=" + fetched + " 新增=" + added
                    + " 过滤(非MailNode/重复)=" + filtered + " 未验证签名=" + unverified
                    + " 解析失败=" + parseFailed + " 自己邮件跳过=" + selfSkipped
                    + " 同步记录=" + syncApplied;
        }
    }

    /**
     * Poll INBOX (+ junk folder) once. Mail with a bad/missing signature is
     * accepted and flagged, never silently dropped. Self-sent mail is
     * de-duplicated by message id instead of unconditionally skipped, so
     * dual-account / alias self-tests work.
     */
    public int pollInbox() throws Exception {
        if (!isLoggedIn()) return 0;
        if (polling) return 0;
        polling = true;
        PollStats stats = new PollStats();
        try {
            ImapClient client = new ImapClient(store.account, 30000, transportFactory);
            ImapClient.FetchResult result =
                    client.fetchNew(store.lastUid, store.inboxUidValidity);
            stats.strategy = result.searchStrategy;
            int added = processFetched(result, stats);
            synchronized (store) {
                store.lastUid = Math.max(store.lastUid, result.newLastUid);
                if (result.uidValidity != 0) store.inboxUidValidity = result.uidValidity;
                if (client.usedEndpoint.length() > 0 && store.account != null) {
                    store.account.imapWorking = client.usedEndpoint;
                }
                store.save();
            }
            // Junk/spam folder: QQ may file chat mail there.
            try {
                added += pollJunkFolder(client, stats);
            } catch (Exception e) {
                log("垃圾箱检查失败: " + e.getMessage());
            }
            synchronized (store) {
                store.lastPollAt = System.currentTimeMillis();
                store.lastPollOkAt = store.lastPollAt;
                store.lastPollError = "";
                store.lastPollStats = stats.toString();
                store.save();
            }
            log("收信完成 " + stats);
            if (added > 0) notifyMessages();
            retryOutbox();
            if (store.syncEnabled) {
                io.execute(new Runnable() {
                    public void run() {
                        try { syncNow(); } catch (Exception ignored) {}
                    }
                });
            }
            return added;
        } catch (Exception e) {
            synchronized (store) {
                store.lastPollAt = System.currentTimeMillis();
                store.lastPollError = friendly(e) + qqAdvice(store.account, e);
                store.lastPollStats = stats.toString();
                store.save();
            }
            log("收信失败: " + e.getMessage());
            throw e;
        } finally {
            polling = false;
        }
    }

    private int pollJunkFolder(ImapClient client, PollStats stats) throws Exception {
        String folder = store.junkFolder;
        if (folder.length() == 0) {
            for (String name : client.listFolders()) {
                if (ImapClient.isJunkFolder(name)) { folder = name; break; }
            }
            if (folder.length() == 0) return 0;
            synchronized (store) {
                store.junkFolder = folder;
                store.save();
            }
        }
        ImapClient.FetchResult result =
                client.fetchJunkFolder(folder, store.junkLastUid, store.junkUidValidity);
        int added = processFetched(result, stats);
        synchronized (store) {
            store.junkLastUid = Math.max(store.junkLastUid, result.newLastUid);
            if (result.uidValidity != 0) store.junkUidValidity = result.uidValidity;
            store.save();
        }
        return added;
    }

    private int processFetched(ImapClient.FetchResult result, PollStats stats) {
        int added = 0;
        for (ImapClient.FetchedMail fm : result.mails) {
            stats.fetched++;
            MailCodec.ParsedMail pm;
            try {
                pm = MailCodec.parse(fm.raw);
            } catch (Exception e) {
                stats.parseFailed++;
                continue;
            }
            if (pm.isSync) {
                stats.syncApplied += applySyncPayload(pm.syncPayload);
                continue;
            }
            if (!pm.isMailNode) { stats.filtered++; continue; }
            if (pm.fromEmail.length() == 0 || pm.messageId.length() == 0) {
                stats.filtered++;
                continue;
            }
            boolean fromSelf = pm.fromEmail.equals(myEmail());
            synchronized (store) {
                if (store.hasMessage(pm.messageId)) {
                    // Includes our own sent copy / mail-copy echo: dedupe.
                    if (fromSelf) stats.selfSkipped++; else stats.filtered++;
                    continue;
                }
            }
            // Signature check: flag, never drop (QQ may rewrite bodies).
            boolean verified = true;
            String verifyNote = "";
            if (pm.signature.length() > 0 && pm.publicKey.length() > 0) {
                String canonical = CryptoIdentity.canonical(
                        pm.messageId, pm.fromEmail, myEmail(), pm.timestamp, pm.bodyText);
                Models.Contact contact;
                synchronized (store) { contact = store.contacts.get(pm.fromEmail); }
                String pinned = contact == null ? "" : contact.publicKey;
                if (pinned.length() > 0 && !pinned.equals(pm.publicKey)) {
                    verified = false;
                    verifyNote = "发送者公钥与已锁定不一致，未验证签名（可能是换设备或冒充）";
                } else if (!CryptoIdentity.verify(pm.publicKey, canonical, pm.signature)) {
                    verified = false;
                    verifyNote = "签名验证失败，未验证签名（邮箱网关可能改写了正文）";
                } else if (pinned.length() == 0 && !fromSelf) {
                    synchronized (store) {
                        Models.Contact c = store.ensureContact(pm.fromEmail, pm.fromNickname);
                        c.publicKey = pm.publicKey;
                        c.keyPinned = true;
                        store.save();
                    }
                    subscribePresence(pm.fromEmail);
                }
            } else {
                verified = false;
                verifyNote = "无签名，未验证（旧版客户端或普通邮件转发）";
            }
            if (!verified) stats.unverified++;
            Models.Message m = new Models.Message();
            m.id = pm.messageId;
            // Self-test / alias mail: keep it visible under the sender.
            m.peerEmail = pm.fromEmail;
            m.fromEmail = pm.fromEmail;
            m.toEmail = myEmail();
            m.body = pm.bodyText;
            m.timestamp = pm.timestamp > 0 ? pm.timestamp : System.currentTimeMillis();
            m.outgoing = false;
            m.status = Models.Message.STATUS_RECEIVED;
            m.via = Models.VIA_MAIL;
            m.read = false;
            m.verified = verified;
            m.verifyNote = verifyNote;
            synchronized (store) {
                store.ensureContact(pm.fromEmail, pm.fromNickname);
                if (store.addMessage(m)) {
                    added++;
                    queueSyncRecord("message", messageRecordData(m));
                    if (listener != null) listener.onNewIncoming(m);
                } else {
                    stats.filtered++;
                }
            }
        }
        return added;
    }

    // ---- sending ----

    public Models.Message queueMessage(String peerEmail, String body) {
        Models.Message m = new Models.Message();
        m.peerEmail = peerEmail.toLowerCase();
        m.fromEmail = myEmail();
        m.toEmail = peerEmail.toLowerCase();
        m.body = body;
        m.timestamp = System.currentTimeMillis();
        m.outgoing = true;
        m.status = Models.Message.STATUS_SENDING;
        m.read = true;
        synchronized (store) {
            store.ensureContact(m.peerEmail, "");
            store.addMessage(m);
        }
        subscribePresence(m.peerEmail);
        notifyMessages();
        return m;
    }

    /** Send (or resend): channels in priority order + optional mail copy. */
    public void sendMessage(final Models.Message m) {
        io.execute(new Runnable() {
            public void run() { sendMessageSync(m); }
        });
    }

    public void sendMessageSync(Models.Message m) {
        String error = null;
        String via = "";
        List<String> tried = new ArrayList<String>();
        try {
            for (String channel : store.channelPriority.split(",")) {
                String ch = channel.trim();
                if (ch.length() == 0) continue;
                tried.add(Models.viaLabel(ch));
                boolean ok = false;
                if (Models.VIA_UDP.equals(ch)) ok = tryUdpDirect(m);
                else if (Models.VIA_RELAY.equals(ch)) ok = tryRelay(m);
                else if (Models.VIA_NODE.equals(ch)) ok = tryNodeDirect(m);
                else if (Models.VIA_MAIL.equals(ch)) {
                    sendViaMail(m);
                    ok = true;
                }
                if (ok) { via = ch; break; }
            }
            if (via.length() == 0) {
                // Mail is the guaranteed fallback even if not in priority list.
                sendViaMail(m);
                via = Models.VIA_MAIL;
            } else if (store.alwaysMailCopy && !Models.VIA_MAIL.equals(via)) {
                try {
                    sendViaMail(m);
                    log("已发送邮箱副本（双通道保险）" + m.id);
                } catch (Exception e) {
                    log("邮箱副本发送失败（直连/中继已成功）: " + e.getMessage());
                }
            }
        } catch (Exception e) {
            error = friendly(e) + qqAdvice(store.account, e);
        }
        synchronized (store) {
            m.via = via;
            if (error == null) {
                m.status = Models.Message.STATUS_SENT;
                m.error = "";
                m.retryCount = 0;
                m.nextRetryAt = 0;
                queueSyncRecord("message", messageRecordData(m));
            } else {
                m.status = Models.Message.STATUS_FAILED;
                m.error = error + "\n已尝试通道：" + join(tried, " → ");
                m.retryCount++;
                long backoff = Math.min(30L * (1L << Math.min(m.retryCount, 6)), 1800L);
                m.nextRetryAt = System.currentTimeMillis() + backoff * 1000L;
            }
            store.save();
        }
        log("发送 " + m.id + " -> " + m.peerEmail + " via=" + via
                + (error == null ? " OK" : " 失败: " + error));
        notifyMessages();
        if (error == null) pushSyncSoon();
    }

    private boolean tryUdpDirect(Models.Message m) {
        if (udpDirect == null || !store.publicNodeEnabled) return false;
        Models.Contact c;
        synchronized (store) { c = store.contacts.get(m.peerEmail); }
        if (c == null || !c.isOnline() || c.udpHost.length() == 0 || c.udpPort <= 0) {
            return false;
        }
        try {
            Map<String, Object> payload = new LinkedHashMap<String, Object>();
            payload.put("body", m.body);
            Map<String, Object> env = buildEnvelope("chat", m.id, m.peerEmail, payload, true);
            return udpDirect.sendReliable(Json.stringify(env), c.udpHost, c.udpPort, 3500);
        } catch (Exception e) {
            return false;
        }
    }

    private boolean tryRelay(Models.Message m) {
        if (mqtt == null || !mqtt.isConnected() || !store.publicNodeEnabled) return false;
        Models.Contact c;
        synchronized (store) { c = store.contacts.get(m.peerEmail); }
        // Without the recipient key we cannot encrypt; handshake via mail
        // first (mail carries our key, presence/mail reply carries theirs).
        if (c == null || c.publicKey.length() == 0) return false;
        try {
            Map<String, Object> payload = new LinkedHashMap<String, Object>();
            payload.put("body", m.body);
            Map<String, Object> env = buildEnvelope("chat", m.id, m.peerEmail, payload, true);
            return mqtt.publish(inboxTopic(m.peerEmail),
                    Json.stringify(env).getBytes(UTF8), 1, false, 6000);
        } catch (Exception e) {
            return false;
        }
    }

    private boolean tryNodeDirect(Models.Message m) {
        Models.Peer peer;
        synchronized (store) { peer = store.peers.get(m.peerEmail); }
        if (peer == null) return false;
        if (!peer.manual && System.currentTimeMillis() - peer.lastSeen > 60000) return false;
        // Stale self-peer: points at our own node server (account switch on
        // the same device) — never direct-deliver to ourselves.
        if (peer.port == nodePort() && Discovery.localAddresses().contains(peer.host)) {
            log("跳过指向本机的 stale 节点条目 " + peer.email + "@" + peer.host);
            return false;
        }
        if (peer.email.equals(myEmail())) return false;
        try {
            Map<String, Object> payload = new LinkedHashMap<String, Object>();
            payload.put("body", m.body);
            Map<String, Object> env = buildEnvelope("chat", m.id, m.peerEmail, payload, true);
            // Receipt id must match, otherwise fall through to mail/relay.
            return NodeServer.postMessage(peer.host, peer.port, Json.stringify(env), 3000);
        } catch (Exception e) {
            return false;
        }
    }

    private void sendViaMail(Models.Message m) throws Exception {
        String canonical = CryptoIdentity.canonical(
                m.id, myEmail(), m.peerEmail, m.timestamp, m.body);
        String signature = identity.sign(canonical);
        String raw = MailCodec.buildEmail(
                store.account, m.peerEmail, m, identity.publicKeyB64, signature);
        SmtpClient smtp = new SmtpClient(store.account, 20000, transportFactory);
        smtp.send(m.peerEmail, raw);
        synchronized (store) {
            if (smtp.usedEndpoint.length() > 0 && store.account != null) {
                store.account.smtpWorking = smtp.usedEndpoint;
                store.save();
            }
        }
    }

    public void sendText(String peerEmail, String body) {
        Models.Message m = queueMessage(peerEmail, body);
        sendMessage(m);
    }

    /** Retry due failed outbox messages (called from poll cycle). */
    public void retryOutbox() {
        List<Models.Message> due;
        synchronized (store) { due = store.failedOutboxDue(System.currentTimeMillis()); }
        for (final Models.Message m : due) {
            synchronized (store) {
                m.status = Models.Message.STATUS_SENDING;
                store.save();
            }
            sendMessage(m);
        }
    }

    public static boolean isValidEmail(String email) {
        if (email == null) return false;
        String e = email.trim();
        int at = e.indexOf('@');
        return at > 0 && at == e.lastIndexOf('@') && at < e.length() - 3
                && e.substring(at + 1).contains(".")
                && !e.contains(" ") && !e.contains("<") && !e.contains(">");
    }

    public void addContact(String email, String nickname) {
        synchronized (store) {
            Models.Contact c = store.ensureContact(email.trim().toLowerCase(), nickname);
            if (nickname != null && nickname.length() > 0) c.nickname = nickname;
            c.updatedAt = System.currentTimeMillis();
            store.save();
            Map<String, Object> data = new LinkedHashMap<String, Object>();
            data.put("email", c.email);
            data.put("nickname", c.nickname);
            data.put("updatedAt", c.updatedAt);
            queueSyncRecord("contact", data);
        }
        subscribePresence(email.trim().toLowerCase());
        notifyMessages();
        pushSyncSoon();
    }

    public void markReadAndSync(String peerEmail) {
        store.markRead(peerEmail);
        Map<String, Object> data = new LinkedHashMap<String, Object>();
        data.put("peerEmail", peerEmail.toLowerCase());
        data.put("readUpTo", System.currentTimeMillis());
        queueSyncRecord("read", data);
        pushSyncSoon();
    }

    public void announceNow() {
        if (discovery != null) discovery.announceOnce();
        publishPresence();
    }

    private static String join(List<String> list, String sep) {
        StringBuilder sb = new StringBuilder();
        for (int i = 0; i < list.size(); i++) {
            if (i > 0) sb.append(sep);
            sb.append(list.get(i));
        }
        return sb.toString();
    }

    // ---- Sync (multi-device) ----

    Map<String, Object> messageRecordData(Models.Message m) {
        Map<String, Object> data = new LinkedHashMap<String, Object>();
        data.put("message", m.toJson());
        return data;
    }

    void queueSyncRecord(String kind, Map<String, Object> data) {
        if (!store.syncEnabled) return;
        Map<String, Object> record = new LinkedHashMap<String, Object>();
        record.put("rid", UUID.randomUUID().toString());
        record.put("deviceId", store.deviceId);
        record.put("ts", System.currentTimeMillis());
        record.put("kind", kind);
        record.put("data", data);
        synchronized (store) {
            store.syncPending.add(record);
            while (store.syncPending.size() > 500) store.syncPending.remove(0);
            store.save();
        }
    }

    private volatile long lastSyncPushAt = 0;

    public void pushSyncSoon() {
        if (!store.syncEnabled || !isLoggedIn()) return;
        long now = System.currentTimeMillis();
        if (now - lastSyncPushAt < 10000) return;
        lastSyncPushAt = now;
        io.execute(new Runnable() {
            public void run() {
                try { syncNow(); } catch (Exception ignored) {}
            }
        });
    }

    public void recordProfileChanged() {
        synchronized (store) {
            store.profileUpdatedAt = System.currentTimeMillis();
            store.save();
        }
        Map<String, Object> data = new LinkedHashMap<String, Object>();
        data.put("nickname", myNickname());
        data.put("avatarColor", store.account == null ? -1 : store.account.avatarColor);
        data.put("updatedAt", store.profileUpdatedAt);
        queueSyncRecord("profile", data);
        publishPresence();
        pushSyncSoon();
    }

    public void recordSettingsChanged() {
        synchronized (store) {
            store.settingsUpdatedAt = System.currentTimeMillis();
            store.save();
        }
        Map<String, Object> data = new LinkedHashMap<String, Object>();
        data.put("pollSeconds", store.pollSeconds);
        data.put("channelPriority", store.channelPriority);
        data.put("alwaysMailCopy", store.alwaysMailCopy);
        data.put("updatedAt", store.settingsUpdatedAt);
        queueSyncRecord("settings", data);
        pushSyncSoon();
    }

    /**
     * Push pending records + pull remote records.
     * Mail path: APPEND to MailNodeSync folder; if CREATE/APPEND is
     * restricted (QQ), fall back to sync mail to self in INBOX.
     * MQTT path: PBKDF2-encrypted retained batch on the sync topic.
     * Returns a human result string; also stored as lastSyncResult.
     */
    public String syncNow() {
        if (!isLoggedIn() || !store.syncEnabled) return "同步未开启";
        StringBuilder result = new StringBuilder();
        // Device heartbeat record.
        Map<String, Object> device = new LinkedHashMap<String, Object>();
        device.put("deviceId", store.deviceId);
        device.put("name", store.deviceName.length() > 0 ? store.deviceName : store.platform);
        device.put("platform", store.platform);
        device.put("lastSeen", System.currentTimeMillis());
        queueSyncRecord("device", device);

        List<Map<String, Object>> pending;
        synchronized (store) {
            pending = new ArrayList<Map<String, Object>>(store.syncPending);
        }
        boolean pushed = pending.isEmpty();
        if (!pending.isEmpty()) {
            String payload = syncPayloadJson(pending);
            if (store.syncViaMqtt && mqtt != null && mqtt.isConnected()) {
                try {
                    Map<String, Object> enc = CryptoBox.encryptSync(
                            myEmail(), store.account.password, payload);
                    Map<String, Object> wrapper = new LinkedHashMap<String, Object>();
                    wrapper.put("type", "sync-batch");
                    wrapper.put("deviceId", store.deviceId);
                    wrapper.put("enc", enc);
                    if (mqtt.publish(syncTopic(myEmail()),
                            Json.stringify(wrapper).getBytes(UTF8), 1, true, 6000)) {
                        pushed = true;
                        result.append("中继推送 ").append(pending.size()).append(" 条；");
                    }
                } catch (Exception e) {
                    result.append("中继推送失败: ").append(e.getMessage()).append("；");
                }
            }
            if (store.syncViaMail) {
                try {
                    ImapClient imap = new ImapClient(store.account, 30000, transportFactory);
                    String raw = MailCodec.buildSyncEmail(store.account, payload);
                    if (imap.ensureFolder(SYNC_FOLDER)) {
                        imap.append(SYNC_FOLDER, raw);
                        result.append("邮箱文件夹推送 ").append(pending.size()).append(" 条；");
                    } else {
                        // QQ may restrict folder creation: sync via INBOX mail.
                        SmtpClient smtp = new SmtpClient(
                                store.account, 20000, transportFactory);
                        smtp.send(myEmail(), raw);
                        result.append("同步文件夹不可用，已改用给自己发同步邮件推送 ")
                                .append(pending.size()).append(" 条；");
                    }
                    pushed = true;
                } catch (Exception e) {
                    result.append("邮箱推送失败: ").append(e.getMessage()).append("；");
                }
            }
            if (pushed) {
                synchronized (store) {
                    store.syncPending.removeAll(pending);
                    for (Map<String, Object> r : pending) {
                        markSyncApplied(Json.str(r, "rid", ""));
                    }
                    store.save();
                }
            }
        }

        int applied = 0;
        if (store.syncViaMail) {
            try {
                ImapClient imap = new ImapClient(store.account, 30000, transportFactory);
                ImapClient.FetchResult fr = imap.fetchSyncFolder(
                        SYNC_FOLDER, store.lastSyncUid, store.syncUidValidity);
                for (ImapClient.FetchedMail fm : fr.mails) {
                    MailCodec.ParsedMail pm = MailCodec.parse(fm.raw);
                    if (pm.isSync) applied += applySyncPayload(pm.syncPayload);
                }
                synchronized (store) {
                    store.lastSyncUid = Math.max(store.lastSyncUid, fr.newLastUid);
                    if (fr.uidValidity != 0) store.syncUidValidity = fr.uidValidity;
                    store.save();
                }
                result.append("邮箱拉取应用 ").append(applied).append(" 条；");
            } catch (Exception e) {
                // Folder may not exist (QQ fallback mode): INBOX sync mail is
                // applied during pollInbox, so this is not fatal.
                result.append("同步文件夹拉取跳过（").append(e.getMessage())
                        .append("），收件箱同步邮件会在收信时应用；");
            }
        }
        synchronized (store) {
            store.lastSyncAt = System.currentTimeMillis();
            store.lastSyncResult = result.length() == 0 ? "已是最新" : result.toString();
            // Register self in device list.
            Models.Device self = new Models.Device();
            self.deviceId = store.deviceId;
            self.name = store.deviceName.length() > 0 ? store.deviceName : store.platform;
            self.platform = store.platform;
            self.lastSeen = System.currentTimeMillis();
            store.devices.put(self.deviceId, self);
            store.save();
        }
        log("同步: " + store.lastSyncResult);
        notifyMessages();
        notifyPeers();
        return store.lastSyncResult;
    }

    private String syncPayloadJson(List<Map<String, Object>> records) {
        Map<String, Object> wrapper = new LinkedHashMap<String, Object>();
        wrapper.put("type", "sync-batch");
        wrapper.put("deviceId", store.deviceId);
        wrapper.put("records", records);
        return Json.stringify(wrapper);
    }

    private void onSyncMqtt(Map<String, Object> wrapper) {
        try {
            if (store.deviceId.equals(Json.str(wrapper, "deviceId", ""))) return;
            Object enc = wrapper.get("enc");
            if (enc instanceof Map) {
                @SuppressWarnings("unchecked")
                Map<String, Object> encMap = (Map<String, Object>) enc;
                String payload = CryptoBox.decryptSync(
                        myEmail(), store.account.password, encMap);
                int applied = applySyncPayload(payload);
                if (applied > 0) {
                    synchronized (store) {
                        store.lastSyncAt = System.currentTimeMillis();
                        store.lastSyncResult = "中继同步应用 " + applied + " 条";
                        store.save();
                    }
                    notifyMessages();
                    notifyPeers();
                }
            }
        } catch (Exception e) {
            log("中继同步解密失败: " + e.getMessage());
        }
    }

    /** Apply a sync batch JSON. Returns records applied. LWW + dedupe. */
    @SuppressWarnings("unchecked")
    public int applySyncPayload(String payloadJson) {
        if (payloadJson == null || payloadJson.length() == 0) return 0;
        int applied = 0;
        try {
            Map<String, Object> wrapper = Json.parseObject(payloadJson);
            Object records = wrapper.get("records");
            if (!(records instanceof List)) return 0;
            for (Object o : (List<Object>) records) {
                if (!(o instanceof Map)) continue;
                Map<String, Object> record = (Map<String, Object>) o;
                String rid = Json.str(record, "rid", "");
                if (rid.length() == 0) continue;
                synchronized (store) {
                    if (store.syncApplied.contains(rid)) continue;
                }
                if (store.deviceId.equals(Json.str(record, "deviceId", ""))) {
                    synchronized (store) { markSyncApplied(rid); store.save(); }
                    continue;
                }
                Object dataObj = record.get("data");
                Map<String, Object> data = dataObj instanceof Map
                        ? (Map<String, Object>) dataObj
                        : new LinkedHashMap<String, Object>();
                String kind = Json.str(record, "kind", "");
                if (applySyncRecord(kind, data)) applied++;
                synchronized (store) {
                    markSyncApplied(rid);
                    store.save();
                }
            }
        } catch (Exception e) {
            log("应用同步记录失败: " + e.getMessage());
        }
        if (applied > 0) notifyMessages();
        return applied;
    }

    private void markSyncApplied(String rid) {
        if (rid.length() == 0) return;
        if (!store.syncApplied.contains(rid)) store.syncApplied.add(rid);
        while (store.syncApplied.size() > 2000) store.syncApplied.remove(0);
    }

    @SuppressWarnings("unchecked")
    private boolean applySyncRecord(String kind, Map<String, Object> data) {
        synchronized (store) {
            if ("message".equals(kind)) {
                Object mo = data.get("message");
                if (!(mo instanceof Map)) return false;
                Models.Message m = Models.Message.fromJson((Map<String, Object>) mo);
                if (store.hasMessage(m.id)) return false;
                if (m.via.length() == 0) m.via = Models.VIA_SYNC;
                store.ensureContact(m.peerEmail, "");
                boolean added = store.addMessage(m);
                return added;
            } else if ("contact".equals(kind)) {
                String email = Json.str(data, "email", "").toLowerCase();
                long updatedAt = Json.lng(data, "updatedAt", 0);
                if (email.length() == 0) return false;
                Models.Contact c = store.ensureContact(email, "");
                if (updatedAt >= c.updatedAt) {
                    String nick = Json.str(data, "nickname", "");
                    if (nick.length() > 0) c.nickname = nick;
                    c.updatedAt = updatedAt;
                    store.save();
                    return true;
                }
                return false;
            } else if ("read".equals(kind)) {
                String peer = Json.str(data, "peerEmail", "").toLowerCase();
                long readUpTo = Json.lng(data, "readUpTo", 0);
                boolean changed = false;
                for (Models.Message m : store.messages) {
                    if (!m.read && m.peerEmail.equals(peer) && m.timestamp <= readUpTo) {
                        m.read = true;
                        changed = true;
                    }
                }
                if (changed) store.save();
                return changed;
            } else if ("profile".equals(kind)) {
                long updatedAt = Json.lng(data, "updatedAt", 0);
                if (updatedAt > store.profileUpdatedAt && store.account != null) {
                    store.account.nickname = Json.str(data, "nickname", store.account.nickname);
                    store.account.avatarColor = (int) Json.lng(data, "avatarColor", -1);
                    store.profileUpdatedAt = updatedAt;
                    store.save();
                    return true;
                }
                return false;
            } else if ("settings".equals(kind)) {
                long updatedAt = Json.lng(data, "updatedAt", 0);
                if (updatedAt > store.settingsUpdatedAt) {
                    store.pollSeconds = (int) Json.lng(data, "pollSeconds", store.pollSeconds);
                    store.channelPriority = Json.str(
                            data, "channelPriority", store.channelPriority);
                    store.alwaysMailCopy = Json.bool(
                            data, "alwaysMailCopy", store.alwaysMailCopy);
                    store.settingsUpdatedAt = updatedAt;
                    store.save();
                    return true;
                }
                return false;
            } else if ("device".equals(kind)) {
                Models.Device d = Models.Device.fromJson(data);
                if (d.deviceId.length() == 0) return false;
                Models.Device existing = store.devices.get(d.deviceId);
                if (existing == null || d.lastSeen > existing.lastSeen) {
                    store.devices.put(d.deviceId, d);
                    store.save();
                    return true;
                }
                return false;
            }
        }
        return false;
    }

    // ---- anti-entropy with contact nodes ----

    /** Exchange message-id lists with an online contact; pull what's missing. */
    public void antiEntropyWith(final String peerEmail) {
        io.execute(new Runnable() {
            public void run() {
                try {
                    List<Object> ids = new ArrayList<Object>();
                    synchronized (store) {
                        for (Models.Message m : store.messagesFor(peerEmail)) {
                            ids.add(m.id);
                            if (ids.size() >= 500) break;
                        }
                    }
                    Map<String, Object> payload = new LinkedHashMap<String, Object>();
                    payload.put("ids", ids);
                    Map<String, Object> env = buildEnvelope("sync-hello",
                            UUID.randomUUID().toString(), peerEmail, payload, true);
                    sendEnvelopeToPeer(peerEmail, env);
                } catch (Exception e) {
                    log("反熵同步失败 " + peerEmail + ": " + e.getMessage());
                }
            }
        });
    }

    private boolean sendEnvelopeToPeer(String peerEmail, Map<String, Object> env) {
        String json = Json.stringify(env);
        Models.Contact c;
        Models.Peer peer;
        synchronized (store) {
            c = store.contacts.get(peerEmail.toLowerCase());
            peer = store.peers.get(peerEmail.toLowerCase());
        }
        if (udpDirect != null && c != null && c.isOnline()
                && c.udpHost.length() > 0 && c.udpPort > 0) {
            if (udpDirect.sendReliable(json, c.udpHost, c.udpPort, 3500)) return true;
        }
        if (mqtt != null && mqtt.isConnected()
                && c != null && c.publicKey.length() > 0) {
            if (mqtt.publish(inboxTopic(peerEmail), json.getBytes(UTF8), 1, false, 6000)) {
                return true;
            }
        }
        if (peer != null && (peer.manual
                || System.currentTimeMillis() - peer.lastSeen < 60000)) {
            return NodeServer.postSync(peer.host, peer.port, json, 3000);
        }
        return false;
    }

    @SuppressWarnings("unchecked")
    private void onSyncHello(String from, Map<String, Object> payload, String via) {
        // They told us their ids: request ones we lack, push ones they lack.
        List<String> theirIds = stringList(payload.get("ids"));
        List<Object> want = new ArrayList<Object>();
        List<Map<String, Object>> give = new ArrayList<Map<String, Object>>();
        synchronized (store) {
            java.util.Set<String> mine = store.messageIds();
            for (String id : theirIds) if (!mine.contains(id)) want.add(id);
            java.util.Set<String> theirs = new java.util.HashSet<String>(theirIds);
            for (Models.Message m : store.messagesFor(from)) {
                if (!theirs.contains(m.id) && give.size() < 100) {
                    give.add(m.toJson());
                }
            }
        }
        try {
            if (!want.isEmpty()) {
                Map<String, Object> p = new LinkedHashMap<String, Object>();
                p.put("ids", want);
                sendEnvelopeToPeer(from, buildEnvelope("sync-request",
                        UUID.randomUUID().toString(), from, p, true));
            }
            if (!give.isEmpty()) {
                Map<String, Object> p = new LinkedHashMap<String, Object>();
                p.put("messages", give);
                sendEnvelopeToPeer(from, buildEnvelope("sync-messages",
                        UUID.randomUUID().toString(), from, p, true));
            }
        } catch (Exception e) {
            log("反熵响应失败: " + e.getMessage());
        }
    }

    @SuppressWarnings("unchecked")
    private void onSyncRequest(String from, Map<String, Object> payload, String via) {
        List<String> ids = stringList(payload.get("ids"));
        List<Map<String, Object>> give = new ArrayList<Map<String, Object>>();
        synchronized (store) {
            for (String id : ids) {
                Models.Message m = store.messageById(id);
                if (m != null && m.peerEmail.equals(from) && give.size() < 100) {
                    give.add(m.toJson());
                }
            }
        }
        if (give.isEmpty()) return;
        try {
            Map<String, Object> p = new LinkedHashMap<String, Object>();
            p.put("messages", give);
            sendEnvelopeToPeer(from, buildEnvelope("sync-messages",
                    UUID.randomUUID().toString(), from, p, true));
        } catch (Exception e) {
            log("反熵补拉响应失败: " + e.getMessage());
        }
    }

    @SuppressWarnings("unchecked")
    private void onSyncMessages(String from, Map<String, Object> payload) {
        Object list = payload.get("messages");
        if (!(list instanceof List)) return;
        int added = 0;
        synchronized (store) {
            for (Object o : (List<Object>) list) {
                if (!(o instanceof Map)) continue;
                Models.Message m = Models.Message.fromJson((Map<String, Object>) o);
                // Only accept messages belonging to this conversation.
                if (!m.peerEmail.equals(from) && !m.fromEmail.equals(from)
                        && !m.toEmail.equals(from)) continue;
                m.peerEmail = from;
                m.via = Models.VIA_SYNC;
                if (store.addMessage(m)) added++;
            }
        }
        if (added > 0) {
            log("反熵同步补齐 " + added + " 条来自 " + from);
            notifyMessages();
        }
    }

    private static List<String> stringList(Object o) {
        List<String> out = new ArrayList<String>();
        if (o instanceof List) {
            for (Object item : (List<?>) o) if (item != null) out.add(String.valueOf(item));
        }
        return out;
    }

    public void shutdown() {
        stopNodeServices();
        io.shutdownNow();
    }
}
