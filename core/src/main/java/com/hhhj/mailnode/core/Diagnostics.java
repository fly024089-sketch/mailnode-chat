package com.hhhj.mailnode.core;

import java.io.BufferedReader;
import java.io.InputStreamReader;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.Socket;
import java.nio.charset.Charset;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;
import javax.net.ssl.SSLSocket;
import javax.net.ssl.SSLSocketFactory;

/**
 * Connection diagnostics: step-by-step checks with timing and the raw
 * server text, so a screenshot pinpoints the failing stage (especially
 * QQ mailbox protocol quirks and proxy/VPN interference).
 */
public final class Diagnostics {
    private Diagnostics() {}

    private static final Charset UTF8 = Charset.forName("UTF-8");

    public static class Step {
        public String name;
        public boolean ok;
        public long ms;
        public String detail = "";
        public String toString() {
            return (ok ? "✓ " : "✗ ") + name + " (" + ms + "ms)"
                    + (detail.length() > 0 ? "\n    " + detail.replace("\n", "\n    ") : "");
        }
    }

    public interface Progress {
        void onStep(Step step);
    }

    private static Step step(String name, long start, boolean ok, String detail) {
        Step s = new Step();
        s.name = name;
        s.ok = ok;
        s.ms = System.currentTimeMillis() - start;
        s.detail = detail == null ? "" : detail;
        return s;
    }

    /** Full diagnostic run. includeSelfMail sends a test mail to self and
     *  verifies it arrives back in the inbox (SMTP accept vs delivery). */
    public static List<Step> run(MailNodeEngine engine, boolean includeSelfMail,
                                 Progress progress) {
        List<Step> steps = new ArrayList<Step>();
        Models.Account account = engine.store().account;
        if (account == null) {
            steps.add(step("账号", System.currentTimeMillis(), false, "未登录"));
            return steps;
        }
        add(steps, progress, dnsStep("DNS 解析 IMAP " + account.imapHost, account.imapHost));
        add(steps, progress, dnsStep("DNS 解析 SMTP " + account.smtpHost, account.smtpHost));
        add(steps, progress, tcpTlsStep("IMAP 连接 " + account.imapHost + ":"
                + account.imapPort + " " + account.imapSecurity,
                account.imapHost, account.imapPort, account.imapSecurity, true));
        add(steps, progress, tcpTlsStep("SMTP 连接 " + account.smtpHost + ":"
                + account.smtpPort + " " + account.smtpSecurity,
                account.smtpHost, account.smtpPort, account.smtpSecurity, false));

        long t = System.currentTimeMillis();
        try {
            ImapClient imap = new ImapClient(account, 30000);
            int count = imap.testLogin();
            add(steps, progress, step("IMAP 登录+打开收件箱", t, true,
                    "收件箱共 " + count + " 封，实际端点 " + imap.usedEndpoint));
        } catch (Exception e) {
            add(steps, progress, step("IMAP 登录+打开收件箱", t, false,
                    "服务器原文: " + e.getMessage()
                            + MailNodeEngine.qqAdvice(account, e)));
        }

        t = System.currentTimeMillis();
        try {
            SmtpClient smtp = new SmtpClient(account, 20000);
            smtp.testAuth();
            add(steps, progress, step("SMTP 登录(AUTH)", t, true,
                    "实际端点 " + smtp.usedEndpoint));
        } catch (Exception e) {
            add(steps, progress, step("SMTP 登录(AUTH)", t, false,
                    "服务器原文: " + e.getMessage()
                            + MailNodeEngine.qqAdvice(account, e)));
        }

        // Receive专项: folders, both SEARCH strategies, last poll stats.
        t = System.currentTimeMillis();
        try {
            String receive = new ImapClient(account, 30000).diagnoseReceive();
            String stats = engine.store().lastPollStats;
            add(steps, progress, step("收信专项（文件夹/搜索方式）", t, true,
                    receive + "上次收信统计: " + (stats.length() == 0 ? "无" : stats)
                            + "\n本地 lastUid=" + engine.store().lastUid
                            + "，垃圾箱文件夹=" + (engine.store().junkFolder.length() == 0
                            ? "未发现" : engine.store().junkFolder)));
        } catch (Exception e) {
            add(steps, progress, step("收信专项（文件夹/搜索方式）", t, false,
                    String.valueOf(e.getMessage())));
        }

        if (includeSelfMail) {
            add(steps, progress, selfMailStep(engine));
        }

        // MQTT relay + STUN
        add(steps, progress, mqttStep(engine));
        t = System.currentTimeMillis();
        StunClient.Mapped mapped = StunClient.queryAny(engine.store().stunServers, 2500);
        add(steps, progress, step("STUN 公网地址", t, mapped != null,
                mapped != null
                        ? "公网映射 " + mapped + " via " + mapped.server
                        + "，往返 " + mapped.rttMs + "ms"
                        : "未能获取（UDP 可能被网络/Clash 等代理拦截），"
                        + "直连可能不可用，中继/邮箱仍可用"));
        return steps;
    }

    private static void add(List<Step> steps, Progress progress, Step s) {
        steps.add(s);
        if (progress != null) progress.onStep(s);
    }

    private static Step dnsStep(String name, String host) {
        long t = System.currentTimeMillis();
        try {
            InetAddress[] addrs = InetAddress.getAllByName(host);
            StringBuilder sb = new StringBuilder();
            for (InetAddress a : addrs) {
                if (sb.length() > 0) sb.append(", ");
                sb.append(a.getHostAddress());
            }
            return step(name, t, true, sb.toString());
        } catch (Exception e) {
            return step(name, t, false, "解析失败: " + e.getMessage()
                    + "（检查网络/DNS/代理规则）");
        }
    }

    /** TCP + TLS probe recording the server greeting / EHLO reply raw text. */
    private static Step tcpTlsStep(String name, String host, int port,
                                   String security, boolean imap) {
        long t = System.currentTimeMillis();
        Socket socket = null;
        try {
            if (Models.SEC_SSL.equals(security)) {
                SSLSocketFactory f = (SSLSocketFactory) SSLSocketFactory.getDefault();
                SSLSocket s = (SSLSocket) f.createSocket();
                s.connect(new InetSocketAddress(host, port), 10000);
                s.setSoTimeout(10000);
                s.startHandshake();
                socket = s;
                String proto = s.getSession().getProtocol();
                String cipher = s.getSession().getCipherSuite();
                BufferedReader r = reader(socket);
                String greeting = readLineTimeout(r);
                return step(name, t, true, "TLS " + proto + " " + cipher
                        + "\n服务器问候: " + greeting);
            } else {
                socket = new Socket();
                socket.connect(new InetSocketAddress(host, port), 10000);
                socket.setSoTimeout(10000);
                BufferedReader r = reader(socket);
                String greeting = readLineTimeout(r);
                String detail = "服务器问候: " + greeting;
                if (!imap) {
                    socket.getOutputStream().write(
                            "EHLO mailnode-diagnostics\r\n".getBytes(UTF8));
                    socket.getOutputStream().flush();
                    StringBuilder ehlo = new StringBuilder();
                    String line;
                    int guard = 0;
                    while ((line = readLineTimeout(r)) != null && guard++ < 20) {
                        ehlo.append(line).append('\n');
                        if (line.length() >= 4 && line.charAt(3) == ' ') break;
                    }
                    detail += "\nEHLO 回复:\n" + ehlo.toString().trim();
                }
                return step(name, t, true, detail);
            }
        } catch (Exception e) {
            return step(name, t, false, "失败: " + e.getClass().getSimpleName()
                    + " " + e.getMessage()
                    + "\n如在用 Clash 等代理，确认该域名/端口没有被拦截，"
                    + "可尝试切换直连规则后重试。");
        } finally {
            try { if (socket != null) socket.close(); } catch (Exception ignored) {}
        }
    }

    private static BufferedReader reader(Socket socket) throws Exception {
        return new BufferedReader(new InputStreamReader(socket.getInputStream(), UTF8));
    }

    private static String readLineTimeout(BufferedReader r) {
        try {
            String line = r.readLine();
            return line == null ? "(服务器关闭连接)" : line;
        } catch (Exception e) {
            return "(读取失败: " + e.getMessage() + ")";
        }
    }

    /** Send a test mail to self and confirm it lands back in the inbox. */
    private static Step selfMailStep(MailNodeEngine engine) {
        long t = System.currentTimeMillis();
        String token = "MN-DIAG-" + UUID.randomUUID().toString().substring(0, 8);
        try {
            Models.Message m = engine.queueMessage(engine.myEmail(),
                    "邮聊自检测试消息 " + token);
            engine.sendMessageSync(m);
            if (!Models.Message.STATUS_SENT.equals(m.status)) {
                return step("给自己发测试邮件", t, false,
                        "发送失败，通道=" + Models.viaLabel(m.via) + "，错误: " + m.error);
            }
            StringBuilder detail = new StringBuilder();
            detail.append("SMTP 已接受，实际通道=").append(Models.viaLabel(m.via))
                    .append("，消息 id=").append(m.id).append("\n");
            boolean arrived = false;
            for (int i = 0; i < 6 && !arrived; i++) {
                Thread.sleep(3000);
                engine.pollInbox();
                synchronized (engine.store()) {
                    for (Models.Message x : engine.store().messages) {
                        if (x.body.contains(token) && !x.outgoing) arrived = true;
                    }
                }
            }
            detail.append(arrived
                    ? "已在收件箱确认到达并被 IMAP 拉取 ✓（投递链路正常）"
                    : "等待约 18 秒未在收件箱确认到达：SMTP 接受了但可能被网关拦截/"
                    + "延迟/投递到其他文件夹，请到邮箱网页版查看收件箱与垃圾箱，"
                    + "并看上面「收信专项」结果。");
            return step("给自己发测试邮件并确认到达", t, arrived, detail.toString());
        } catch (Exception e) {
            return step("给自己发测试邮件并确认到达", t, false,
                    "失败: " + e.getMessage());
        }
    }

    private static Step mqttStep(MailNodeEngine engine) {
        long t = System.currentTimeMillis();
        if (engine.isMqttConnected()) {
            return step("公网中继(MQTT)", t, true,
                    "已连接：" + engine.mqttStatus());
        }
        // Probe brokers in order with a short-lived client.
        StringBuilder detail = new StringBuilder();
        for (String broker : new ArrayList<String>(engine.store().brokers)) {
            String[] parts = broker.split(":");
            if (parts.length < 2) continue;
            int port;
            try { port = Integer.parseInt(parts[1]); } catch (Exception e) { continue; }
            boolean tls = parts.length < 3 || "tls".equalsIgnoreCase(parts[2]);
            MqttClient probe = new MqttClient(
                    "mailnode-diag-" + UUID.randomUUID().toString().substring(0, 8),
                    new MqttClient.Listener() {
                        public void onMessage(String topic, byte[] payload, boolean r) {}
                        public void onDisconnected(String reason) {}
                    });
            try {
                probe.connect(parts[0], port, tls, null, null, 8000);
                detail.append(broker).append(" 连接成功");
                probe.disconnect();
                return step("公网中继(MQTT)", t, true, detail.toString());
            } catch (Exception e) {
                detail.append(broker).append(" 失败: ").append(e.getMessage()).append("\n");
            }
        }
        return step("公网中继(MQTT)", t, false,
                detail.toString().trim()
                        + "\n中继不可用时消息仍可走邮箱；可在设置里换/加自建中继。");
    }

    /**
     * Dual-account self-test: send a test message to another mailbox (or
     * self) and report channel, SMTP acceptance and (for self) arrival.
     */
    public static String dualAccountSelfTest(MailNodeEngine engine, String targetEmail) {
        StringBuilder sb = new StringBuilder();
        String token = "MN-SELFTEST-" + UUID.randomUUID().toString().substring(0, 8);
        sb.append("双账号自测 → ").append(targetEmail).append("\n");
        sb.append("对方通道状态: ").append(engine.channelStatus(targetEmail)).append("\n");
        Models.Message m = engine.queueMessage(targetEmail,
                "邮聊双账号自测消息 " + token + "（收到说明投递正常）");
        engine.sendMessageSync(m);
        sb.append("发送结果: ").append(m.status)
                .append("，实际通道=").append(Models.viaLabel(m.via)).append("\n");
        if (m.error != null && m.error.length() > 0) {
            sb.append("错误: ").append(m.error).append("\n");
        }
        if (targetEmail.equalsIgnoreCase(engine.myEmail())) {
            boolean arrived = false;
            try {
                for (int i = 0; i < 6 && !arrived; i++) {
                    Thread.sleep(3000);
                    engine.pollInbox();
                    synchronized (engine.store()) {
                        for (Models.Message x : engine.store().messages) {
                            if (x.body.contains(token) && !x.outgoing) arrived = true;
                        }
                    }
                }
            } catch (Exception e) {
                sb.append("收信确认失败: ").append(e.getMessage()).append("\n");
            }
            sb.append(arrived ? "收件箱确认到达 ✓\n"
                    : "未确认到达：请查邮箱网页版收件箱/垃圾箱与收信专项诊断\n");
        } else {
            sb.append("请在对方设备/邮箱网页版确认是否收到（主题含 MailNode）；\n")
                    .append("若对方邮箱网页版也没有，说明投递被网关拦截或地址填错，")
                    .append("请核对对方完整邮箱：").append(targetEmail).append("\n");
        }
        sb.append("上次收信统计: ").append(engine.store().lastPollStats);
        return sb.toString();
    }

    public static String format(List<Step> steps) {
        StringBuilder sb = new StringBuilder();
        for (Step s : steps) sb.append(s.toString()).append("\n");
        return sb.toString();
    }
}
