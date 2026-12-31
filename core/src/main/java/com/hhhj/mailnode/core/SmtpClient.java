package com.hhhj.mailnode.core;

import java.io.IOException;
import java.util.ArrayList;
import java.util.List;

/**
 * Minimal SMTP client: EHLO, STARTTLS, AUTH LOGIN/PLAIN, MAIL/RCPT/DATA.
 *
 * v1.1 provider-hardening:
 *  - EHLO uses the mailbox domain (some providers, incl. QQ, distrust
 *    "mailnode.local" and may reject or spam-folder the mail).
 *  - Endpoint fallback: 465 SSL <-> 587 STARTTLS (and the remembered
 *    working endpoint is tried first). The endpoint that worked is
 *    reported back so the engine can remember and display it.
 */
public class SmtpClient {
    private final Models.Account account;
    private final int timeoutMs;
    private final MailTransport.Factory factory;
    /** "host:port:SEC" that succeeded on the last operation, "" if none. */
    public String usedEndpoint = "";
    public String lastError = "";

    public SmtpClient(Models.Account account) { this(account, 20000, null); }

    public SmtpClient(Models.Account account, int timeoutMs) {
        this(account, timeoutMs, null);
    }

    public SmtpClient(Models.Account account, int timeoutMs, MailTransport.Factory factory) {
        this.account = account;
        this.timeoutMs = timeoutMs;
        this.factory = factory == null ? MailTransport.SOCKET_FACTORY : factory;
    }

    public static class SmtpException extends IOException {
        public SmtpException(String msg) { super(msg); }
    }

    private static class Reply {
        int code;
        String text = "";
        List<String> lines = new ArrayList<String>();
    }

    static class Endpoint {
        String host; int port; String security;
        Endpoint(String h, int p, String s) { host = h; port = p; security = s; }
        String key() { return host + ":" + port + ":" + security; }
    }

    /** Candidate endpoints in try-order: remembered working, configured, alternate. */
    private List<Endpoint> endpoints() {
        List<Endpoint> out = new ArrayList<Endpoint>();
        Endpoint working = parseEndpoint(account.smtpWorking);
        if (working != null) addUnique(out, working);
        addUnique(out, new Endpoint(account.smtpHost, account.smtpPort, account.smtpSecurity));
        // Alternate submission endpoint on the same host.
        if (account.smtpPort == 465) {
            addUnique(out, new Endpoint(account.smtpHost, 587, Models.SEC_STARTTLS));
        } else if (account.smtpPort == 587) {
            addUnique(out, new Endpoint(account.smtpHost, 465, Models.SEC_SSL));
        }
        return out;
    }

    private static void addUnique(List<Endpoint> list, Endpoint e) {
        for (Endpoint x : list) if (x.key().equals(e.key())) return;
        list.add(e);
    }

    static Endpoint parseEndpoint(String s) {
        if (s == null || s.length() == 0) return null;
        String[] parts = s.split(":");
        if (parts.length != 3) return null;
        try {
            return new Endpoint(parts[0], Integer.parseInt(parts[1]), parts[2]);
        } catch (Exception e) {
            return null;
        }
    }

    private Reply readReply(MailTransport t) throws IOException {
        Reply r = new Reply();
        while (true) {
            String line = t.readLine();
            if (line == null) throw new SmtpException("SMTP 服务器关闭了连接");
            r.lines.add(line);
            if (line.length() >= 3) {
                try { r.code = Integer.parseInt(line.substring(0, 3)); }
                catch (Exception ignored) { r.code = 0; }
            }
            r.text = line.length() > 4 ? line.substring(4) : "";
            if (line.length() < 4 || line.charAt(3) != '-') break;
        }
        return r;
    }

    private void expect(Reply r, int... codes) throws SmtpException {
        for (int c : codes) if (r.code == c) return;
        throw new SmtpException("SMTP 错误 " + r.code + ": " + r.text);
    }

    private String ehloName() {
        String domain = ProviderPresets.domainOf(account.email);
        return domain.length() > 0 ? domain : "mailnode.local";
    }

    private MailTransport connectAndAuth(Endpoint ep) throws IOException {
        MailTransport t = factory.connect(ep.host, ep.port, ep.security, timeoutMs);
        try {
            expect(readReply(t), 220);
            List<String> ext = ehlo(t);
            if (Models.SEC_STARTTLS.equals(ep.security)) {
                t.writeLine("STARTTLS");
                expect(readReply(t), 220);
                t.startTls(ep.host, timeoutMs);
                ext = ehlo(t);
            }
            auth(t, ext);
            return t;
        } catch (IOException e) {
            t.close();
            throw e;
        }
    }

    private List<String> ehlo(MailTransport t) throws IOException {
        t.writeLine("EHLO " + ehloName());
        Reply r = readReply(t);
        if (r.code != 250) {
            t.writeLine("HELO " + ehloName());
            expect(readReply(t), 250);
            return new ArrayList<String>();
        }
        List<String> ext = new ArrayList<String>();
        for (String line : r.lines) {
            if (line.length() > 4) ext.add(line.substring(4).trim().toUpperCase());
        }
        return ext;
    }

    private void auth(MailTransport t, List<String> extensions) throws IOException {
        String user = account.email;
        String pass = account.password;
        boolean plain = false;
        boolean login = false;
        for (String e : extensions) {
            if (e.startsWith("AUTH")) {
                if (e.contains("PLAIN")) plain = true;
                if (e.contains("LOGIN")) login = true;
            }
        }
        if (!plain && !login) { plain = true; login = true; } // try anyway
        IOException last = null;
        if (login) {
            try {
                // Classic two-step AUTH LOGIN. The initial-response form
                // ("AUTH LOGIN <base64-user>") is not accepted by every
                // provider (QQ included in some deployments), so always
                // wait for the 334 Username:/Password: challenges.
                t.writeLine("AUTH LOGIN");
                Reply r = readReply(t);
                if (r.code == 334) {
                    t.writeLine(java.util.Base64.getEncoder()
                            .encodeToString(user.getBytes(MailTransport.UTF8)));
                    r = readReply(t);
                    if (r.code == 334) {
                        t.writeLine(java.util.Base64.getEncoder()
                                .encodeToString(pass.getBytes(MailTransport.UTF8)));
                        r = readReply(t);
                    }
                }
                expect(r, 235);
                return;
            } catch (IOException e) {
                last = e;
                try { t.writeLine("RSET"); readReply(t); } catch (Exception ignored) {}
            }
        }
        if (plain) {
            String token = java.util.Base64.getEncoder().encodeToString(
                    ("\0" + user + "\0" + pass).getBytes(MailTransport.UTF8));
            t.writeLine("AUTH PLAIN " + token);
            Reply r = readReply(t);
            if (r.code == 334) {
                t.writeLine(token);
                r = readReply(t);
            }
            expect(r, 235);
            return;
        }
        if (last != null) throw last;
        throw new SmtpException("SMTP 服务器不支持 AUTH LOGIN/PLAIN");
    }

    /** Test SMTP AUTH only, with endpoint fallback. Throws concrete error. */
    public void testAuth() throws IOException {
        IOException last = null;
        for (Endpoint ep : endpoints()) {
            try {
                MailTransport t = connectAndAuth(ep);
                usedEndpoint = ep.key();
                try {
                    t.writeLine("QUIT");
                    readReply(t);
                } catch (Exception ignored) {
                } finally {
                    t.close();
                }
                return;
            } catch (IOException e) {
                last = e;
                lastError = ep.key() + " " + e.getMessage();
            }
        }
        if (last != null) throw last;
        throw new SmtpException("SMTP 连接失败");
    }

    /** Send a fully-built RFC 5322 message, with endpoint fallback. */
    public void send(String toEmail, String rawMessage) throws IOException {
        IOException last = null;
        for (Endpoint ep : endpoints()) {
            MailTransport t = null;
            try {
                t = connectAndAuth(ep);
                t.writeLine("MAIL FROM:<" + account.email + ">");
                expect(readReply(t), 250);
                t.writeLine("RCPT TO:<" + toEmail + ">");
                expect(readReply(t), 250, 251);
                t.writeLine("DATA");
                expect(readReply(t), 354);
                // Dot-stuffing: lines starting with '.' get an extra dot.
                String stuffed = rawMessage.replace("\r\n.", "\r\n..");
                if (stuffed.startsWith(".")) stuffed = "." + stuffed;
                if (!stuffed.endsWith("\r\n")) stuffed += "\r\n";
                t.write(stuffed.getBytes(MailTransport.UTF8));
                t.writeLine(".");
                expect(readReply(t), 250);
                usedEndpoint = ep.key();
                try {
                    t.writeLine("QUIT");
                    readReply(t);
                } catch (Exception ignored) {
                }
                return;
            } catch (IOException e) {
                last = e;
                lastError = ep.key() + " " + e.getMessage();
            } finally {
                if (t != null) t.close();
            }
        }
        if (last != null) throw last;
        throw new SmtpException("SMTP 发送失败");
    }
}
