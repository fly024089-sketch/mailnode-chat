import com.hhhj.mailnode.core.*;

import java.io.File;
import java.nio.charset.Charset;
import java.nio.file.Files;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/** End-to-end core tests against tests/fake_mail_servers.py. */
public class TestHarness {
    static int passed = 0;
    static int failed = 0;

    static void check(String name, boolean cond, String detail) {
        if (cond) {
            passed++;
            System.out.println("PASS " + name);
        } else {
            failed++;
            System.out.println("FAIL " + name + " :: " + detail);
        }
    }

    static Models.Account account(String email, String nickname, int smtpPort, int imapPort) {
        Models.Account a = new Models.Account();
        a.email = email;
        a.nickname = nickname;
        a.password = "test-auth-code";
        a.imapHost = "127.0.0.1";
        a.imapPort = imapPort;
        a.imapSecurity = Models.SEC_NONE;
        a.smtpHost = "127.0.0.1";
        a.smtpPort = smtpPort;
        a.smtpSecurity = Models.SEC_NONE;
        return a;
    }

    static boolean waitStatus(Models.Message m, String status, long timeoutMs) throws Exception {
        long end = System.currentTimeMillis() + timeoutMs;
        while (System.currentTimeMillis() < end) {
            if (status.equals(m.status)) return true;
            if (Models.Message.STATUS_FAILED.equals(m.status)) return false;
            Thread.sleep(100);
        }
        return status.equals(m.status);
    }

    static boolean pipeMode = false;
    static String httpClientPy = "";

    /** POST JSON to a node server; returns true on HTTP 200. */
    static boolean httpPost(int port, String json) throws Exception {
        if (!pipeMode) return NodeServer.postMessage("127.0.0.1", port, json, 3000);
        File tmp = File.createTempFile("mailnode-post", ".json");
        Files.write(tmp.toPath(), json.getBytes(Charset.forName("UTF-8")));
        String out = runPython(httpClientPy, "post", String.valueOf(port), tmp.getAbsolutePath());
        tmp.delete();
        return "200".equals(out.trim());
    }

    static Map<String, Object> httpGetInfo(int port) throws Exception {
        if (!pipeMode) return NodeServer.fetchInfo("127.0.0.1", port, 3000);
        String out = runPython(httpClientPy, "get", String.valueOf(port), "/info");
        return Json.parseObject(out);
    }

    static String runPython(String... cmd) throws Exception {
        String[] full = new String[cmd.length + 1];
        full[0] = "python3";
        System.arraycopy(cmd, 0, full, 1, cmd.length);
        Process proc = new ProcessBuilder(full).redirectErrorStream(true).start();
        java.io.ByteArrayOutputStream bos = new java.io.ByteArrayOutputStream();
        byte[] buf = new byte[4096];
        int n;
        java.io.InputStream in = proc.getInputStream();
        while ((n = in.read(buf)) > 0) bos.write(buf, 0, n);
        proc.waitFor();
        return new String(bos.toByteArray(), Charset.forName("UTF-8"));
    }

    public static void main(String[] args) throws Exception {
        int smtpPort = Integer.parseInt(args[0]);
        int imapPort = Integer.parseInt(args[1]);
        File dir = new File(args[2]);
        dir.mkdirs();
        // pipe mode: in-memory fake mail servers + python HTTP client, for
        // sandboxes that block outbound TCP from the JVM. Protocol code under
        // test is identical; only the socket creation is replaced.
        pipeMode = args.length > 3 && "pipe".equals(args[3]);
        boolean headerSearch = !(args.length > 4 && "no-header-search".equals(args[4]));
        httpClientPy = System.getProperty("mailnode.httpClient", "tests/http_client.py");
        FakeMailServers fake = pipeMode
                ? new FakeMailServers(smtpPort, imapPort, headerSearch) : null;
        System.out.println("mode=" + (pipeMode ? "pipe" : "tcp")
                + " headerSearch=" + headerSearch);

        // ---- provider presets ----
        Models.Account qq = new Models.Account();
        qq.email = "someone@qq.com";
        ProviderPresets.applyTo(qq);
        check("preset qq", "imap.qq.com".equals(qq.imapHost) && qq.imapPort == 993
                && "smtp.qq.com".equals(qq.smtpHost) && qq.smtpPort == 465, qq.imapHost + "/" + qq.smtpHost);
        Models.Account gmail = new Models.Account();
        gmail.email = "someone@gmail.com";
        ProviderPresets.applyTo(gmail);
        check("preset gmail", "imap.gmail.com".equals(gmail.imapHost)
                && gmail.smtpPort == 587 && Models.SEC_STARTTLS.equals(gmail.smtpSecurity),
                gmail.smtpHost + ":" + gmail.smtpPort);
        Models.Account n163 = new Models.Account();
        n163.email = "someone@163.com";
        ProviderPresets.applyTo(n163);
        check("preset 163", "imap.163.com".equals(n163.imapHost) && "smtp.163.com".equals(n163.smtpHost), n163.imapHost);
        Models.Account unknown = new Models.Account();
        unknown.email = "me@mycompany.example";
        ProviderPresets.applyTo(unknown);
        check("preset unknown domain", "imap.mycompany.example".equals(unknown.imapHost)
                && "smtp.mycompany.example".equals(unknown.smtpHost), unknown.imapHost);

        // ---- codec ----
        String encoded = MailCodec.encodeHeaderWord("小明 的消息");
        check("encoded-word roundtrip", "小明 的消息".equals(MailCodec.decodeHeaderWords(encoded)), encoded);
        String qpMail = "From: a@test.local\r\nTo: <b@test.local>\r\n"
                + "Subject: [MailNode] hi\r\nX-MailNode: 1\r\nX-MailNode-Id: qp-1\r\n"
                + "Content-Type: text/plain; charset=UTF-8\r\n"
                + "Content-Transfer-Encoding: quoted-printable\r\n\r\n"
                + "=E4=BD=A0=E5=A5=BD=EF=BC=8C=E4=B8=96=E7=95=8C\r\n";
        MailCodec.ParsedMail qp = MailCodec.parse(qpMail.getBytes(Charset.forName("UTF-8")));
        check("quoted-printable body", "你好，世界".equals(qp.bodyText) && qp.isMailNode, qp.bodyText);
        String multipart = "From: a@test.local\r\nTo: <b@test.local>\r\n"
                + "Subject: [MailNode] hi\r\nX-MailNode: 1\r\nX-MailNode-Id: mp-1\r\n"
                + "Content-Type: multipart/alternative; boundary=\"BB\"\r\n\r\n"
                + "--BB\r\nContent-Type: text/plain; charset=UTF-8\r\n\r\n纯文本部分\r\n"
                + "--BB\r\nContent-Type: text/html; charset=UTF-8\r\n\r\n<p>html</p>\r\n"
                + "--BB--\r\n";
        MailCodec.ParsedMail mp = MailCodec.parse(multipart.getBytes(Charset.forName("UTF-8")));
        check("multipart text/plain", "纯文本部分".equals(mp.bodyText), mp.bodyText);

        // ---- store persistence + obfuscation ----
        File storeFile = new File(dir, "store-test.json");
        Store s1 = new Store(storeFile);
        s1.account = account("alice@test.local", "爱丽丝", smtpPort, imapPort);
        Models.Message sm = new Models.Message();
        sm.peerEmail = "bob@test.local";
        sm.fromEmail = "alice@test.local";
        sm.toEmail = "bob@test.local";
        sm.body = "持久化测试";
        sm.outgoing = true;
        sm.status = Models.Message.STATUS_SENT;
        s1.addMessage(sm);
        s1.save();
        String rawStore = new String(Files.readAllBytes(storeFile.toPath()), Charset.forName("UTF-8"));
        check("password not plaintext in store", !rawStore.contains("test-auth-code"), "plaintext found");
        Store s2 = new Store(storeFile);
        check("store reload", s2.account != null && "alice@test.local".equals(s2.account.email)
                && "test-auth-code".equals(s2.account.password)
                && s2.messages.size() == 1 && "持久化测试".equals(s2.messages.get(0).body),
                "messages=" + s2.messages.size());

        // ---- engines A (alice) and B (bob) ----
        MailNodeEngine alice = new MailNodeEngine(new File(dir, "alice.json"));
        MailNodeEngine bob = new MailNodeEngine(new File(dir, "bob.json"));
        if (fake != null) {
            alice.setMailTransportFactory(fake);
            bob.setMailTransportFactory(fake);
        }
        alice.store().nodePort = 0;
        alice.store().discoveryPort = 40211;
        bob.store().nodePort = 0;
        bob.store().discoveryPort = 40212;
        for (MailNodeEngine e : new MailNodeEngine[]{alice, bob}) {
            e.store().publicNodeEnabled = false;
            e.store().syncEnabled = false;
        }

        MailNodeEngine.LoginResult ok = alice.testLogin(
                account("alice@test.local", "爱丽丝", smtpPort, imapPort));
        check("login success (IMAP+SMTP)", ok.ok, ok.error);
        Models.Account bad = account("alice@test.local", "爱丽丝", smtpPort, imapPort);
        bad.password = "wrong-password";
        MailNodeEngine.LoginResult badResult = alice.testLogin(bad);
        check("login failure rejected", !badResult.ok && badResult.error.length() > 0, badResult.error);

        alice.completeLogin(account("alice@test.local", "爱丽丝", smtpPort, imapPort));
        bob.completeLogin(account("bob@test.local", "鲍勃", smtpPort, imapPort));
        check("node servers running", alice.isNodeRunning() && bob.isNodeRunning()
                && alice.nodePort() > 0 && bob.nodePort() > 0,
                alice.nodePort() + "/" + bob.nodePort());

        // ---- mail transport A -> B ----
        Models.Message mailMsg = alice.queueMessage("bob@test.local", "你好鲍勃，这是邮件消息！第一行\n第二行 .点开头");
        alice.sendMessage(mailMsg);
        check("smtp send via mail", waitStatus(mailMsg, Models.Message.STATUS_SENT, 10000)
                && "mail".equals(mailMsg.via), mailMsg.status + "/" + mailMsg.via + "/" + mailMsg.error);

        int added = bob.pollInbox();
        List<Models.Message> bobMsgs = bob.store().messagesFor("alice@test.local");
        check("imap poll receives mail message", added == 1 && bobMsgs.size() == 1
                && bobMsgs.get(0).body.contains("你好鲍勃，这是邮件消息！")
                && bobMsgs.get(0).body.contains("第二行 .点开头")
                && "mail".equals(bobMsgs.get(0).via),
                "added=" + added + " size=" + bobMsgs.size()
                        + (bobMsgs.isEmpty() ? "" : " body=" + bobMsgs.get(0).body));
        check("ordinary inbox mail ignored", bob.store().messages.size() == 1,
                "total=" + bob.store().messages.size());
        int addedAgain = bob.pollInbox();
        check("incremental poll no duplicates", addedAgain == 0, "added=" + addedAgain);
        bob.store().lastUid = 0;
        bob.store().save();
        int addedAfterReset = bob.pollInbox();
        check("dedupe by message id after uid reset", addedAfterReset == 0
                && bob.store().messagesFor("alice@test.local").size() == 1,
                "added=" + addedAfterReset);

        // ---- node direct A -> B ----
        if (pipeMode) {
            // Outbound TCP from the JVM is blocked in this sandbox, so seed the
            // peer the way LAN discovery would, and expect mail fallback. The
            // node receive path is verified below over real TCP (python client).
            Models.Peer seeded = new Models.Peer();
            seeded.email = "bob@test.local";
            seeded.nickname = "鲍勃";
            seeded.host = "127.0.0.1";
            seeded.port = bob.nodePort();
            seeded.publicKey = bob.identity().publicKeyB64;
            seeded.lastSeen = System.currentTimeMillis();
            seeded.manual = true;
            alice.store().peers.put(seeded.email, seeded);
            alice.store().save();
        } else {
            Models.Peer peer = alice.addManualPeer("127.0.0.1", bob.nodePort());
            check("manual peer info", "bob@test.local".equals(peer.email)
                    && peer.publicKey.length() > 0, peer.email);
        }
        Models.Message nodeMsg = alice.queueMessage("bob@test.local", "节点直连消息，收到请回复");
        alice.sendMessage(nodeMsg);
        boolean nodeSent = waitStatus(nodeMsg, Models.Message.STATUS_SENT, 15000);
        if (pipeMode) {
            check("node unreachable -> mail fallback", nodeSent && "mail".equals(nodeMsg.via),
                    nodeMsg.status + "/" + nodeMsg.via + "/" + nodeMsg.error);
            bob.pollInbox();
        } else {
            check("node direct send", nodeSent && "node".equals(nodeMsg.via),
                    nodeMsg.status + "/" + nodeMsg.via + "/" + nodeMsg.error);
        }
        Thread.sleep(300);
        List<Models.Message> bobMsgs2 = bob.store().messagesFor("alice@test.local");
        boolean gotNode = false;
        for (Models.Message m : bobMsgs2) {
            if ("节点直连消息，收到请回复".equals(m.body)) gotNode = true;
        }
        check("second message received + verified", gotNode, "size=" + bobMsgs2.size());

        // ---- valid signed node message over HTTP ----
        long ts0 = System.currentTimeMillis();
        String okCanonical = CryptoIdentity.canonical("node-ok-1", "alice@test.local",
                "bob@test.local", ts0, "通过节点服务器收到的消息");
        Map<String, Object> okMsg = new LinkedHashMap<String, Object>();
        okMsg.put("type", "message");
        okMsg.put("id", "node-ok-1");
        okMsg.put("from", "alice@test.local");
        okMsg.put("to", "bob@test.local");
        okMsg.put("nickname", "爱丽丝");
        okMsg.put("body", "通过节点服务器收到的消息");
        okMsg.put("timestamp", ts0);
        okMsg.put("publicKey", alice.identity().publicKeyB64);
        okMsg.put("signature", alice.identity().sign(okCanonical));
        boolean okAccepted = httpPost(bob.nodePort(), Json.stringify(okMsg));
        boolean okStored = false;
        for (Models.Message m : bob.store().messagesFor("alice@test.local")) {
            if ("node-ok-1".equals(m.id) && "node".equals(m.via)) okStored = true;
        }
        check("valid node message accepted via HTTP", okAccepted && okStored,
                "accepted=" + okAccepted + " stored=" + okStored);
        boolean dupAccepted = httpPost(bob.nodePort(), Json.stringify(okMsg));
        int dupCount = 0;
        for (Models.Message m : bob.store().messagesFor("alice@test.local")) {
            if ("node-ok-1".equals(m.id)) dupCount++;
        }
        check("node duplicate deduped", dupAccepted && dupCount == 1, "count=" + dupCount);

        // ---- tampered signature rejected ----
        long ts = System.currentTimeMillis();
        String canonical = CryptoIdentity.canonical("tamper-1", "alice@test.local",
                "bob@test.local", ts, "原始内容");
        Map<String, Object> tampered = new LinkedHashMap<String, Object>();
        tampered.put("type", "message");
        tampered.put("id", "tamper-1");
        tampered.put("from", "alice@test.local");
        tampered.put("to", "bob@test.local");
        tampered.put("nickname", "爱丽丝");
        tampered.put("body", "被篡改的内容");
        tampered.put("timestamp", ts);
        tampered.put("publicKey", alice.identity().publicKeyB64);
        tampered.put("signature", alice.identity().sign(canonical));
        boolean tamperAccepted = httpPost(bob.nodePort(), Json.stringify(tampered));
        check("tampered message rejected", !tamperAccepted, "accepted=" + tamperAccepted);

        // ---- impersonation with different key rejected (pinned key) ----
        CryptoIdentity impostor = CryptoIdentity.generate();
        String impCanonical = CryptoIdentity.canonical("imp-1", "alice@test.local",
                "bob@test.local", ts, "我是冒充者");
        Map<String, Object> imp = new LinkedHashMap<String, Object>();
        imp.put("type", "message");
        imp.put("id", "imp-1");
        imp.put("from", "alice@test.local");
        imp.put("to", "bob@test.local");
        imp.put("body", "我是冒充者");
        imp.put("timestamp", ts);
        imp.put("publicKey", impostor.publicKeyB64);
        imp.put("signature", impostor.sign(impCanonical));
        boolean impAccepted = httpPost(bob.nodePort(), Json.stringify(imp));
        check("impersonation (key mismatch) rejected", !impAccepted, "accepted=" + impAccepted);

        // ---- TOFU: unknown sender with valid signature accepted + pinned ----
        CryptoIdentity carol = CryptoIdentity.generate();
        String carolCanonical = CryptoIdentity.canonical("carol-1", "carol@test.local",
                "bob@test.local", ts, "你好，我是卡罗尔");
        Map<String, Object> carolMsg = new LinkedHashMap<String, Object>();
        carolMsg.put("type", "message");
        carolMsg.put("id", "carol-1");
        carolMsg.put("from", "carol@test.local");
        carolMsg.put("to", "bob@test.local");
        carolMsg.put("nickname", "卡罗尔");
        carolMsg.put("body", "你好，我是卡罗尔");
        carolMsg.put("timestamp", ts);
        carolMsg.put("publicKey", carol.publicKeyB64);
        carolMsg.put("signature", carol.sign(carolCanonical));
        boolean carolAccepted = httpPost(bob.nodePort(), Json.stringify(carolMsg));
        Models.Contact carolContact = bob.store().contacts.get("carol@test.local");
        check("TOFU unknown sender pinned", carolAccepted && carolContact != null
                && carol.publicKeyB64.equals(carolContact.publicKey),
                "accepted=" + carolAccepted);

        // ---- node /info + health ----
        Map<String, Object> info = httpGetInfo(bob.nodePort());
        check("node /info", info != null && "bob@test.local".equals(Json.str(info, "email", ""))
                && Json.str(info, "publicKey", "").length() > 0, String.valueOf(info));

        // ================= v1.1 tests =================

        // ---- QQ strategy: HEADER search empty must not hide mail ----
        {
            FakeMailServers qqFake = new FakeMailServers(smtpPort, imapPort, true);
            qqFake.headerSearchEmpty = true; // QQ-like OK-but-empty
            MailNodeEngine qqUser = new MailNodeEngine(new File(dir, "qq.json"));
            qqUser.setMailTransportFactory(qqFake);
            qqUser.store().nodeEnabled = false;
            qqUser.store().publicNodeEnabled = false;
            qqUser.store().syncEnabled = false;
            Models.Account qqAcc = account("me@qq.com", "我", smtpPort, imapPort);
            qqUser.completeLogin(qqAcc);
            // Friend sends a MailNode mail into the shared mailbox.
            Models.Account friendAcc = account("friend@163.com", "朋友", smtpPort, imapPort);
            MailNodeEngine friend = new MailNodeEngine(new File(dir, "friend.json"));
            friend.setMailTransportFactory(qqFake);
            friend.store().nodeEnabled = false;
            friend.store().publicNodeEnabled = false;
            friend.store().syncEnabled = false;
            friend.completeLogin(friendAcc);
            Models.Message qm = friend.queueMessage("me@qq.com", "QQ收信测试消息");
            friend.sendMessageSync(qm);
            int qqAdded = qqUser.pollInbox();
            check("qq receive via ALL+HEADER.FIELDS (HEADER empty)",
                    qqAdded >= 1
                            && qqUser.store().lastPollStats.contains("QQ策略")
                            && !qqUser.store().messagesFor("friend@163.com").isEmpty(),
                    "added=" + qqAdded + " stats=" + qqUser.store().lastPollStats);
            // Junk folder mail is also collected.
            String junkRaw = "From: friend@163.com\r\nTo: <me@qq.com>\r\n"
                    + "Subject: [MailNode] hi\r\nX-MailNode: 1\r\n"
                    + "X-MailNode-Id: junk-1\r\nX-MailNode-Timestamp: "
                    + System.currentTimeMillis() + "\r\n"
                    + "Content-Type: text/plain; charset=UTF-8\r\n\r\n"
                    + "垃圾箱里的消息\r\n";
            qqFake.addToFolder("Junk", junkRaw);
            qqUser.pollInbox();
            boolean junkGot = false;
            for (Models.Message mm : qqUser.store().messagesFor("friend@163.com")) {
                if ("junk-1".equals(mm.id)) junkGot = true;
            }
            check("junk folder mail collected", junkGot, "junk not received");
            // Bad-signature mail is flagged, not dropped.
            String badRaw = "From: friend@163.com\r\nTo: <me@qq.com>\r\n"
                    + "Subject: [MailNode] hi\r\nX-MailNode: 1\r\n"
                    + "X-MailNode-Id: badsig-1\r\nX-MailNode-Timestamp: "
                    + System.currentTimeMillis() + "\r\n"
                    + "X-MailNode-PubKey: " + friend.identity().publicKeyB64 + "\r\n"
                    + "X-MailNode-Signature: aW52YWxpZA==\r\n"
                    + "Content-Type: text/plain; charset=UTF-8\r\n\r\n"
                    + "签名异常但不能丢\r\n";
            qqFake.addToFolder("INBOX", badRaw);
            qqUser.pollInbox();
            Models.Message badMsg = qqUser.store().messageById("badsig-1");
            check("bad signature mail flagged not dropped",
                    badMsg != null && !badMsg.verified
                            && badMsg.verifyNote.length() > 0,
                    badMsg == null ? "dropped" : badMsg.verifyNote);
            qqUser.shutdown();
            friend.shutdown();
        }

        // ---- SMTP/IMAP endpoint fallback ----
        {
            final FakeMailServers fbFake = new FakeMailServers(587, 143, true);
            MailTransport.Factory flaky = new MailTransport.Factory() {
                public MailTransport connect(String host, int port, String security,
                                             int timeoutMs) throws java.io.IOException {
                    if (port == 465 || port == 993) {
                        throw new java.net.ConnectException("refused (simulated)");
                    }
                    return fbFake.connect(host, port, security, timeoutMs);
                }
            };
            Models.Account fbAcc = account("fb@test.local", "回退", 465, 993);
            fbAcc.smtpSecurity = Models.SEC_SSL;
            fbAcc.imapSecurity = Models.SEC_SSL;
            SmtpClient smtp = new SmtpClient(fbAcc, 5000, flaky);
            smtp.testAuth();
            check("smtp 465->587 fallback", smtp.usedEndpoint.contains(":587:"),
                    smtp.usedEndpoint);
            ImapClient imap = new ImapClient(fbAcc, 5000, flaky);
            imap.testLogin();
            check("imap 993->143 fallback", imap.usedEndpoint.contains(":143:"),
                    imap.usedEndpoint);
        }

        // ---- STUN parse ----
        {
            byte[] tid = new byte[12];
            for (int i = 0; i < 12; i++) tid[i] = (byte) (i + 1);
            byte[] req = StunClient.encodeBindingRequest(tid);
            check("stun request encode", req.length == 20 && req[1] == 1
                    && req[4] == 0x21 && req[8] == 1, "len=" + req.length);
            // Craft XOR-MAPPED-ADDRESS response for 203.0.113.7:54321
            byte[] resp = new byte[32];
            resp[0] = 0x01; resp[1] = 0x01;
            resp[2] = 0; resp[3] = 12;
            resp[4] = 0x21; resp[5] = 0x12; resp[6] = (byte) 0xA4; resp[7] = 0x42;
            System.arraycopy(tid, 0, resp, 8, 12);
            resp[20] = 0x00; resp[21] = 0x20; resp[22] = 0; resp[23] = 8;
            resp[24] = 0; resp[25] = 1;
            int xport = 54321 ^ 0x2112;
            resp[26] = (byte) (xport >> 8); resp[27] = (byte) xport;
            int xip = ((203 << 24) | (0 << 16) | (113 << 8) | 7) ^ 0x2112A442;
            resp[28] = (byte) (xip >> 24); resp[29] = (byte) (xip >> 16);
            resp[30] = (byte) (xip >> 8); resp[31] = (byte) xip;
            StunClient.Mapped mapped = StunClient.parseBindingResponse(resp, resp.length, tid);
            check("stun xor-mapped parse", mapped != null
                    && "203.0.113.7".equals(mapped.host) && mapped.port == 54321,
                    String.valueOf(mapped));
        }

        // ---- UDP reliable direct over in-memory hub ----
        {
            UdpDirect.Hub hub = new UdpDirect.Hub();
            final List<String> received = new java.util.concurrent.CopyOnWriteArrayList<String>();
            UdpDirect a = new UdpDirect(hub.endpoint(41001), new UdpDirect.Listener() {
                public void onEnvelope(String json, String host, int port) {}
                public void onProbe(String host, int port) {}
            });
            UdpDirect b = new UdpDirect(hub.endpoint(41002), new UdpDirect.Listener() {
                public void onEnvelope(String json, String host, int port) {
                    received.add(json);
                }
                public void onProbe(String host, int port) {}
            });
            a.start(); b.start();
            StringBuilder big = new StringBuilder();
            for (int i = 0; i < 300; i++) big.append("打洞直连分片测试");
            boolean sent = a.sendReliable(big.toString(), "127.0.0.1", 41002, 5000);
            Thread.sleep(300);
            check("udp reliable chunked delivery", sent && received.size() == 1
                    && received.get(0).equals(big.toString()),
                    "sent=" + sent + " received=" + received.size());
            a.stop(); b.stop();
        }

        // ---- MQTT presence + encrypted relay ----
        {
            FakeMqttBroker broker = new FakeMqttBroker();
            FakeMailServers mqttMail = new FakeMailServers(smtpPort, imapPort, true);
            MailNodeEngine carolE = new MailNodeEngine(new File(dir, "carol.json"));
            MailNodeEngine daveE = new MailNodeEngine(new File(dir, "dave.json"));
            for (MailNodeEngine e : new MailNodeEngine[]{carolE, daveE}) {
                e.setMailTransportFactory(mqttMail);
                e.setMqttTransportFactory(broker);
                e.store().nodeEnabled = false;
                e.store().publicNodeEnabled = true;
                e.store().syncEnabled = false;
                e.store().alwaysMailCopy = false;
                e.store().brokers.clear();
                e.store().brokers.add("fake.broker:8883:tls");
            }
            carolE.completeLogin(account("carol@test.local", "卡罗尔", smtpPort, imapPort));
            daveE.completeLogin(account("dave@test.local", "大卫", smtpPort, imapPort));
            carolE.addContact("dave@test.local", "大卫");
            daveE.addContact("carol@test.local", "卡罗尔");
            carolE.subscribePresence("dave@test.local");
            daveE.subscribePresence("carol@test.local");
            carolE.publishPresence();
            daveE.publishPresence();
            boolean presenceOk = false;
            for (int i = 0; i < 50 && !presenceOk; i++) {
                Thread.sleep(200);
                Models.Contact dc = carolE.store().contacts.get("dave@test.local");
                presenceOk = dc != null && dc.isOnline() && dc.publicKey.length() > 0;
            }
            check("mqtt presence online + key learned", presenceOk,
                    "mqtt=" + carolE.mqttStatus());
            Models.Message relayMsg = carolE.queueMessage("dave@test.local",
                    "中继加密消息，broker 看不到正文");
            carolE.sendMessageSync(relayMsg);
            boolean relayGot = false;
            for (int i = 0; i < 50 && !relayGot; i++) {
                Thread.sleep(200);
                for (Models.Message mm : daveE.store().messagesFor("carol@test.local")) {
                    if (mm.body.contains("中继加密消息")) relayGot = true;
                }
            }
            boolean plaintextLeaked = false;
            for (byte[] payload : broker.publishedPayloads) {
                if (new String(payload, Charset.forName("UTF-8"))
                        .contains("中继加密消息")) plaintextLeaked = true;
            }
            check("mqtt relay encrypted delivery", relayGot
                    && "relay".equals(relayMsg.via) && !plaintextLeaked,
                    "got=" + relayGot + " via=" + relayMsg.via
                            + " leaked=" + plaintextLeaked + " err=" + relayMsg.error);

            // Anti-entropy: daveE has a message carolE lacks; carolE pulls it.
            Models.Message onlyDave = new Models.Message();
            onlyDave.id = "entropy-1";
            onlyDave.peerEmail = "carol@test.local";
            onlyDave.fromEmail = "carol@test.local";
            onlyDave.toEmail = "dave@test.local";
            onlyDave.body = "反熵补齐的消息";
            onlyDave.outgoing = false;
            onlyDave.status = Models.Message.STATUS_RECEIVED;
            daveE.store().addMessage(onlyDave);
            carolE.antiEntropyWith("dave@test.local");
            boolean entropyGot = false;
            for (int i = 0; i < 50 && !entropyGot; i++) {
                Thread.sleep(200);
                entropyGot = carolE.store().messageById("entropy-1") != null;
            }
            check("anti-entropy sync pull", entropyGot, "not pulled");
            carolE.shutdown();
            daveE.shutdown();
        }

        // ---- multi-device sync via IMAP folder + fallback self-mail ----
        {
            FakeMailServers syncFake = new FakeMailServers(smtpPort, imapPort, true);
            MailNodeEngine phone = new MailNodeEngine(new File(dir, "eve-phone.json"));
            MailNodeEngine desktop = new MailNodeEngine(new File(dir, "eve-desktop.json"));
            for (MailNodeEngine e : new MailNodeEngine[]{phone, desktop}) {
                e.setMailTransportFactory(syncFake);
                e.store().nodeEnabled = false;
                e.store().publicNodeEnabled = false;
                e.store().syncEnabled = true;
                e.store().syncViaMail = true;
                e.store().syncViaMqtt = false;
                e.store().deviceName = e == phone ? "手机" : "电脑";
                e.store().platform = e == phone ? "Android" : "Windows";
            }
            phone.completeLogin(account("eve@test.local", "伊芙", smtpPort, imapPort));
            desktop.completeLogin(account("eve@test.local", "伊芙", smtpPort, imapPort));
            phone.addContact("frank@test.local", "弗兰克");
            Models.Message syncMsg = phone.queueMessage("frank@test.local", "同步到电脑的消息");
            phone.sendMessageSync(syncMsg);
            String syncResult = phone.syncNow();
            check("sync push to IMAP folder", syncFake.folderSize("MailNodeSync") > 0,
                    syncResult + " folder=" + syncFake.folderSize("MailNodeSync"));
            desktop.syncNow();
            boolean syncGot = desktop.store().messageById(syncMsg.id) != null
                    && desktop.store().contacts.containsKey("frank@test.local");
            check("sync pull merges message+contact", syncGot,
                    "desktop messages=" + desktop.store().messages.size());
            int before = desktop.store().messages.size();
            desktop.syncNow();
            check("sync dedupe on re-pull",
                    desktop.store().messages.size() == before,
                    "before=" + before + " after=" + desktop.store().messages.size());
            boolean deviceSeen = false;
            for (Models.Device d : desktop.store().devices.values()) {
                if ("手机".equals(d.name)) deviceSeen = true;
            }
            check("sync device list", deviceSeen,
                    "devices=" + desktop.store().devices.size());

            // CREATE restricted (QQ-like): fallback to sync mail to self.
            syncFake.createRestricted = true;
            // Simulate a fresh account/device pair without the folder.
            FakeMailServers qqSyncFake = new FakeMailServers(smtpPort, imapPort, true);
            qqSyncFake.createRestricted = true;
            MailNodeEngine qqPhone = new MailNodeEngine(new File(dir, "qqsync-phone.json"));
            MailNodeEngine qqDesktop = new MailNodeEngine(new File(dir, "qqsync-desktop.json"));
            for (MailNodeEngine e : new MailNodeEngine[]{qqPhone, qqDesktop}) {
                e.setMailTransportFactory(qqSyncFake);
                e.store().nodeEnabled = false;
                e.store().publicNodeEnabled = false;
                e.store().syncEnabled = true;
                e.store().syncViaMail = true;
                e.store().syncViaMqtt = false;
            }
            qqPhone.completeLogin(account("me2@qq.com", "我二", smtpPort, imapPort));
            qqDesktop.completeLogin(account("me2@qq.com", "我二", smtpPort, imapPort));
            qqPhone.addContact("gina@test.local", "吉娜");
            String fbResult = qqPhone.syncNow();
            for (int i = 0; i < 25
                    && !qqDesktop.store().contacts.containsKey("gina@test.local"); i++) {
                qqDesktop.pollInbox();
                Thread.sleep(200);
            }
            check("sync fallback self-mail when CREATE restricted",
                    fbResult.contains("同步邮件")
                            && qqDesktop.store().contacts.containsKey("gina@test.local"),
                    fbResult);
            phone.shutdown();
            desktop.shutdown();
            qqPhone.shutdown();
            qqDesktop.shutdown();
        }

        alice.shutdown();
        bob.shutdown();
        System.out.println("RESULT passed=" + passed + " failed=" + failed);
        System.exit(failed == 0 ? 0 : 1);
    }
}
