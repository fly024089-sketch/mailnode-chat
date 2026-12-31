import com.hhhj.mailnode.core.MailTransport;

import java.io.BufferedReader;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.InputStreamReader;
import java.io.OutputStream;
import java.io.PipedInputStream;
import java.io.PipedOutputStream;
import java.nio.charset.Charset;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * In-memory fake IMAP+SMTP servers speaking the real wire protocol over
 * piped streams, so the production SMTP/IMAP client code is exercised
 * end to end without a network. tests/fake_mail_servers.py is the same
 * server over real TCP sockets (used in CI where outbound TCP is allowed).
 * Accepted password: "test-auth-code".
 *
 * v1.1: folders (INBOX / Junk / MailNodeSync via CREATE+APPEND), LIST,
 * HEADER.FIELDS fetch, AUTHENTICATE PLAIN, and failure modes for QQ
 * behaviour (HEADER search returns OK-but-empty, CREATE restricted).
 */
public class FakeMailServers implements MailTransport.Factory {
    private static final Charset UTF8 = Charset.forName("UTF-8");
    private final Map<String, List<byte[]>> folders =
            new LinkedHashMap<String, List<byte[]>>();
    private final boolean headerSearch;
    private final int smtpPort;
    private final int imapPort;
    public boolean headerSearchEmpty = false; // QQ-like: OK but no results
    public boolean createRestricted = false;  // QQ-like: CREATE refused
    public final List<String> smtpLog = new ArrayList<String>();

    public FakeMailServers(int smtpPort, int imapPort, boolean headerSearch) {
        this.smtpPort = smtpPort;
        this.imapPort = imapPort;
        this.headerSearch = headerSearch;
        List<byte[]> inbox = new ArrayList<byte[]>();
        inbox.add(("From: News <news@example.com>\r\nTo: <bob@test.local>\r\n"
                + "Subject: daily news\r\nContent-Type: text/plain; charset=UTF-8\r\n\r\n"
                + "hello ordinary mail\r\n").getBytes(UTF8));
        folders.put("INBOX", inbox);
        folders.put("Junk", new ArrayList<byte[]>());
    }

    public synchronized void addToFolder(String folder, String raw) {
        List<byte[]> list = folders.get(folder);
        if (list == null) {
            list = new ArrayList<byte[]>();
            folders.put(folder, list);
        }
        list.add(raw.getBytes(UTF8));
    }

    public synchronized int folderSize(String folder) {
        List<byte[]> list = folders.get(folder);
        return list == null ? -1 : list.size();
    }

    public MailTransport connect(String host, int port, String security, int timeoutMs)
            throws IOException {
        PipedInputStream clientIn = new PipedInputStream(65536);
        PipedOutputStream serverOut = new PipedOutputStream(clientIn);
        PipedInputStream serverIn = new PipedInputStream(65536);
        PipedOutputStream clientOut = new PipedOutputStream(serverIn);
        final boolean smtp = port == smtpPort;
        final InputStream sin = serverIn;
        final OutputStream sout = serverOut;
        Thread t = new Thread(new Runnable() {
            public void run() {
                try {
                    if (smtp) handleSmtp(sin, sout);
                    else handleImap(sin, sout);
                } catch (Exception ignored) {
                } finally {
                    try { sout.close(); } catch (Exception ignored) {}
                    try { sin.close(); } catch (Exception ignored) {}
                }
            }
        }, smtp ? "fake-smtp" : "fake-imap");
        t.setDaemon(true);
        t.start();
        return new MailTransport(clientIn, clientOut);
    }

    private static void send(OutputStream out, String line) throws IOException {
        out.write((line + "\r\n").getBytes(UTF8));
        out.flush();
    }

    private void handleSmtp(InputStream in, OutputStream out) throws IOException {
        BufferedReader r = new BufferedReader(new InputStreamReader(in, UTF8));
        send(out, "220 fake.local ESMTP ready");
        boolean authed = false;
        String line;
        while ((line = r.readLine()) != null) {
            synchronized (smtpLog) { smtpLog.add(line); }
            String up = line.toUpperCase();
            if (up.startsWith("EHLO") || up.startsWith("HELO")) {
                send(out, "250-fake.local greets");
                send(out, "250 AUTH LOGIN PLAIN");
            } else if ("STARTTLS".equals(up)) {
                send(out, "220 2.0.0 Ready to start TLS");
            } else if (up.startsWith("AUTH LOGIN")) {
                String[] parts = line.split("\\s+");
                if (parts.length < 3) {
                    send(out, "334 " + b64("Username:"));
                    r.readLine();
                }
                send(out, "334 " + b64("Password:"));
                String pass = unb64(r.readLine());
                if ("test-auth-code".equals(pass)) {
                    authed = true;
                    send(out, "235 2.7.0 Authentication successful");
                } else {
                    send(out, "535 5.7.8 Authentication credentials invalid");
                }
            } else if (up.startsWith("AUTH PLAIN")) {
                String[] parts = line.split("\\s+");
                String token = parts.length >= 3 ? parts[2] : "";
                if (token.length() == 0) {
                    send(out, "334 ");
                    token = r.readLine();
                }
                String decoded = unb64(token);
                String pass = decoded.substring(decoded.lastIndexOf('\0') + 1);
                if ("test-auth-code".equals(pass)) {
                    authed = true;
                    send(out, "235 2.7.0 Authentication successful");
                } else {
                    send(out, "535 5.7.8 Authentication credentials invalid");
                }
            } else if (up.startsWith("MAIL FROM")) {
                send(out, authed ? "250 2.1.0 Ok" : "530 5.7.0 Authentication required");
            } else if (up.startsWith("RCPT TO")) {
                send(out, "250 2.1.5 Ok");
            } else if ("DATA".equals(up)) {
                send(out, "354 End data with <CR><LF>.<CR><LF>");
                ByteArrayOutputStream bos = new ByteArrayOutputStream();
                String dl;
                while ((dl = r.readLine()) != null) {
                    if (".".equals(dl)) break;
                    if (dl.startsWith("..")) dl = dl.substring(1);
                    bos.write((dl + "\r\n").getBytes(UTF8));
                }
                synchronized (folders) { folders.get("INBOX").add(bos.toByteArray()); }
                send(out, "250 2.0.0 Ok: queued");
            } else if ("RSET".equals(up) || "NOOP".equals(up)) {
                send(out, "250 2.0.0 Ok");
            } else if ("QUIT".equals(up)) {
                send(out, "221 2.0.0 Bye");
                break;
            } else {
                send(out, "502 5.5.2 Command not recognized");
            }
        }
    }

    private void handleImap(InputStream in, OutputStream out) throws IOException {
        BufferedReader r = new BufferedReader(new InputStreamReader(in, UTF8));
        send(out, "* OK fake IMAP ready");
        String currentFolder = "INBOX";
        String line;
        while ((line = r.readLine()) != null) {
            String[] parts = line.split(" ", 3);
            if (parts.length < 2) continue;
            String tag = parts[0];
            String cmd = parts[1].toUpperCase();
            String rest = parts.length > 2 ? parts[2] : "";
            if ("LOGIN".equals(cmd)) {
                List<String> quoted = parseQuoted(rest);
                String pass = quoted.size() >= 2 ? quoted.get(1) : "";
                if ("test-auth-code".equals(pass)) {
                    send(out, tag + " OK LOGIN completed");
                } else {
                    send(out, tag + " NO [AUTHENTICATIONFAILED] Invalid credentials");
                }
            } else if ("AUTHENTICATE".equals(cmd)) {
                String[] sub = rest.split("\\s+");
                String token = sub.length >= 2 ? sub[1] : "";
                if (token.length() == 0) {
                    send(out, "+ ");
                    token = r.readLine();
                }
                String decoded = unb64(token);
                String pass = decoded.substring(decoded.lastIndexOf('\0') + 1);
                if ("test-auth-code".equals(pass)) {
                    send(out, tag + " OK AUTHENTICATE completed");
                } else {
                    send(out, tag + " NO [AUTHENTICATIONFAILED] Invalid credentials");
                }
            } else if ("STARTTLS".equals(cmd)) {
                send(out, tag + " OK Begin TLS negotiation");
            } else if ("ID".equals(cmd)) {
                send(out, "* ID (\"name\" \"fake\")");
                send(out, tag + " OK ID completed");
            } else if ("CAPABILITY".equals(cmd)) {
                send(out, "* CAPABILITY IMAP4rev1 UIDPLUS ID");
                send(out, tag + " OK CAPABILITY completed");
            } else if ("LIST".equals(cmd)) {
                synchronized (folders) {
                    for (String name : folders.keySet()) {
                        send(out, "* LIST (\\HasNoChildren) \"/\" \"" + name + "\"");
                    }
                }
                send(out, tag + " OK LIST completed");
            } else if ("CREATE".equals(cmd)) {
                List<String> quoted = parseQuoted(rest);
                String name = quoted.isEmpty() ? rest.trim() : quoted.get(0);
                if (createRestricted) {
                    send(out, tag + " NO [CANNOT] CREATE restricted");
                } else {
                    synchronized (folders) {
                        if (!folders.containsKey(name)) {
                            folders.put(name, new ArrayList<byte[]>());
                        }
                    }
                    send(out, tag + " OK CREATE completed");
                }
            } else if ("APPEND".equals(cmd)) {
                List<String> quoted = parseQuoted(rest);
                String name = quoted.isEmpty() ? "INBOX" : quoted.get(0);
                int brace = rest.lastIndexOf('{');
                int len = 0;
                if (brace >= 0 && rest.endsWith("}")) {
                    len = Integer.parseInt(rest.substring(brace + 1, rest.length() - 1));
                }
                send(out, "+ Ready for literal data");
                byte[] data = readExactly(r, len);
                r.readLine(); // trailing CRLF line
                synchronized (folders) {
                    List<byte[]> list = folders.get(name);
                    if (list == null) {
                        send(out, tag + " NO [TRYCREATE] No such folder");
                        continue;
                    }
                    list.add(data);
                }
                send(out, tag + " OK APPEND completed");
            } else if ("SELECT".equals(cmd) || "EXAMINE".equals(cmd)) {
                List<String> quoted = parseQuoted(rest);
                String name = quoted.isEmpty() ? rest.trim() : quoted.get(0);
                int n;
                synchronized (folders) {
                    List<byte[]> list = folders.get(name);
                    if (list == null) {
                        send(out, tag + " NO [NONEXISTENT] No such folder");
                        continue;
                    }
                    currentFolder = name;
                    n = list.size();
                }
                send(out, "* FLAGS (\\Answered \\Flagged \\Deleted \\Seen \\Draft)");
                send(out, "* " + n + " EXISTS");
                send(out, "* 0 RECENT");
                send(out, "* OK [UIDNEXT " + (n + 1) + "] Predicted next UID");
                send(out, "* OK [UIDVALIDITY 1] UIDs valid");
                send(out, tag + " OK [READ-WRITE] SELECT completed");
            } else if ("UID".equals(cmd)) {
                String[] sub = rest.split(" ", 2);
                String subcmd = sub[0].toUpperCase();
                String subrest = sub.length > 1 ? sub[1] : "";
                List<byte[]> mailbox;
                synchronized (folders) {
                    mailbox = new ArrayList<byte[]>(folders.get(currentFolder));
                }
                if ("SEARCH".equals(subcmd)) {
                    boolean header = subrest.toUpperCase().contains("HEADER");
                    if (header && !headerSearch) {
                        send(out, tag + " BAD HEADER search not supported");
                        continue;
                    }
                    StringBuilder sb = new StringBuilder("* SEARCH");
                    if (!(header && headerSearchEmpty)) {
                        for (int i = 0; i < mailbox.size(); i++) {
                            if (header) {
                                String raw = new String(mailbox.get(i), UTF8);
                                if (!raw.contains("X-MailNode: 1")) continue;
                            }
                            sb.append(' ').append(i + 1);
                        }
                    }
                    send(out, sb.toString());
                    send(out, tag + " OK SEARCH completed");
                } else if ("FETCH".equals(subcmd)) {
                    int uid = Integer.parseInt(subrest.split(" ")[0]);
                    byte[] raw = uid >= 1 && uid <= mailbox.size()
                            ? mailbox.get(uid - 1) : new byte[0];
                    if (subrest.toUpperCase().contains("HEADER.FIELDS")) {
                        String head = headerBlock(new String(raw, UTF8));
                        byte[] headBytes = head.getBytes(UTF8);
                        out.write(("* " + uid + " FETCH (UID " + uid
                                + " BODY[HEADER.FIELDS (X-MAILNODE X-MAILNODE-SYNC SUBJECT FROM)] {"
                                + headBytes.length + "}\r\n").getBytes(UTF8));
                        out.write(headBytes);
                        out.write(")\r\n".getBytes(UTF8));
                        out.flush();
                    } else {
                        out.write(("* " + uid + " FETCH (UID " + uid + " BODY[] {"
                                + raw.length + "}\r\n").getBytes(UTF8));
                        out.write(raw);
                        out.write(")\r\n".getBytes(UTF8));
                        out.flush();
                    }
                    send(out, tag + " OK FETCH completed");
                } else {
                    send(out, tag + " BAD unknown UID command");
                }
            } else if ("NOOP".equals(cmd)) {
                send(out, tag + " OK NOOP completed");
            } else if ("LOGOUT".equals(cmd)) {
                send(out, "* BYE logging out");
                send(out, tag + " OK LOGOUT completed");
                break;
            } else {
                send(out, tag + " BAD unknown command");
            }
        }
    }

    private static String headerBlock(String raw) {
        int split = raw.indexOf("\r\n\r\n");
        String head = split >= 0 ? raw.substring(0, split) : raw;
        StringBuilder sb = new StringBuilder();
        for (String line : head.split("\r\n")) {
            String up = line.toUpperCase();
            if (up.startsWith("X-MAILNODE") || up.startsWith("SUBJECT:")
                    || up.startsWith("FROM:")) {
                sb.append(line).append("\r\n");
            }
        }
        sb.append("\r\n");
        return sb.toString();
    }

    private static byte[] readExactly(BufferedReader r, int len) throws IOException {
        // APPEND literal may contain CRLF; read char-by-char (UTF-8 test data).
        StringBuilder sb = new StringBuilder();
        int read = 0;
        while (read < len) {
            int c = r.read();
            if (c < 0) break;
            sb.append((char) c);
            read += String.valueOf((char) c).getBytes(UTF8).length;
        }
        return sb.toString().getBytes(UTF8);
    }

    private static List<String> parseQuoted(String s) {
        List<String> out = new ArrayList<String>();
        StringBuilder cur = new StringBuilder();
        boolean inQ = false;
        boolean esc = false;
        for (int i = 0; i < s.length(); i++) {
            char c = s.charAt(i);
            if (esc) { cur.append(c); esc = false; }
            else if (c == '\\' && inQ) esc = true;
            else if (c == '"') {
                if (inQ) { out.add(cur.toString()); cur.setLength(0); }
                inQ = !inQ;
            } else if (inQ) cur.append(c);
        }
        return out;
    }

    private static String b64(String s) {
        return java.util.Base64.getEncoder().encodeToString(s.getBytes(UTF8));
    }

    private static String unb64(String s) {
        if (s == null) return "";
        try {
            return new String(java.util.Base64.getDecoder().decode(s.trim()), UTF8);
        } catch (Exception e) {
            return "";
        }
    }
}
