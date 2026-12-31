package com.hhhj.mailnode.core;

import java.io.IOException;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Locale;

/**
 * Minimal IMAP client: LOGIN / AUTHENTICATE PLAIN, ID (required by some
 * providers e.g. NetEase), SELECT, UID SEARCH, UID FETCH with literal
 * parsing, CREATE / APPEND for the sync folder.
 *
 * v1.1 provider-hardening:
 *  - Endpoint fallback 993 SSL <-> 143 STARTTLS, remembered working
 *    endpoint tried first and reported back.
 *  - QQ/Foxmail: UID SEARCH HEADER is unreliable there (unsupported or
 *    returns empty while mail exists), so QQ domains go straight to
 *    "UID SEARCH ALL incremental + HEADER.FIELDS pre-filter" and never
 *    depend on HEADER SEARCH. Other providers try HEADER, then
 *    CHARSET UTF-8 HEADER, then the same ALL+HEADER.FIELDS fallback
 *    whenever the result is empty or an error — an empty HEADER result
 *    is never trusted as "no new mail".
 *  - UIDVALIDITY is parsed; when it changes the caller resets lastUid.
 */
public class ImapClient {
    private final Models.Account account;
    private final int timeoutMs;
    private final MailTransport.Factory factory;
    private int tagSeq = 0;
    public String usedEndpoint = "";
    public String lastError = "";

    public ImapClient(Models.Account account) { this(account, 30000, null); }

    public ImapClient(Models.Account account, int timeoutMs) {
        this(account, timeoutMs, null);
    }

    public ImapClient(Models.Account account, int timeoutMs, MailTransport.Factory factory) {
        this.account = account;
        this.timeoutMs = timeoutMs;
        this.factory = factory == null ? MailTransport.SOCKET_FACTORY : factory;
    }

    public static class ImapException extends IOException {
        public ImapException(String msg) { super(msg); }
    }

    public static class FetchedMail {
        public long uid;
        public byte[] raw;
    }

    public static class FetchResult {
        public List<FetchedMail> mails = new ArrayList<FetchedMail>();
        public long newLastUid;
        public int inboxExists;
        public boolean usedHeaderSearch;
        public long uidValidity;
        public String searchStrategy = "";
    }

    private static class Response {
        String status = ""; // OK / NO / BAD
        String text = "";
        List<String> untagged = new ArrayList<String>();
        List<FetchedMail> fetched = new ArrayList<FetchedMail>();
        List<String> headerLiterals = new ArrayList<String>();
    }

    private static class Endpoint {
        String host; int port; String security;
        Endpoint(String h, int p, String s) { host = h; port = p; security = s; }
        String key() { return host + ":" + port + ":" + security; }
    }

    private List<Endpoint> endpoints() {
        List<Endpoint> out = new ArrayList<Endpoint>();
        SmtpClient.Endpoint w = SmtpClient.parseEndpoint(account.imapWorking);
        if (w != null) addUnique(out, new Endpoint(w.host, w.port, w.security));
        addUnique(out, new Endpoint(account.imapHost, account.imapPort, account.imapSecurity));
        if (account.imapPort == 993) {
            addUnique(out, new Endpoint(account.imapHost, 143, Models.SEC_STARTTLS));
        } else if (account.imapPort == 143) {
            addUnique(out, new Endpoint(account.imapHost, 993, Models.SEC_SSL));
        }
        return out;
    }

    private static void addUnique(List<Endpoint> list, Endpoint e) {
        for (Endpoint x : list) if (x.key().equals(e.key())) return;
        list.add(e);
    }

    public static boolean isQqDomain(String email) {
        String d = ProviderPresets.domainOf(email);
        return "qq.com".equals(d) || "foxmail.com".equals(d) || "vip.qq.com".equals(d);
    }

    private String nextTag() { return "MN" + (++tagSeq); }

    private static String quote(String s) {
        return "\"" + s.replace("\\", "\\\\").replace("\"", "\\\"") + "\"";
    }

    private Response command(MailTransport t, String cmd) throws IOException {
        String tag = nextTag();
        t.writeLine(tag + " " + cmd);
        return readResponse(t, tag);
    }

    private Response readResponse(MailTransport t, String tag) throws IOException {
        Response r = new Response();
        while (true) {
            String line = t.readLine();
            if (line == null) throw new ImapException("IMAP 服务器关闭了连接");
            if (line.startsWith(tag + " ")) {
                String rest = line.substring(tag.length() + 1);
                int sp = rest.indexOf(' ');
                r.status = sp < 0 ? rest : rest.substring(0, sp);
                r.text = sp < 0 ? "" : rest.substring(sp + 1);
                return r;
            }
            if (line.startsWith("+")) {
                // Continuation (APPEND / AUTHENTICATE handled by callers that
                // read it themselves); surface as status "+".
                r.status = "+";
                r.text = line;
                return r;
            }
            // Untagged line possibly carrying a literal: * 3 FETCH (UID 9 BODY[] {123}
            byte[] literal = null;
            String full = line;
            while (true) {
                int brace = full.lastIndexOf('{');
                if (brace >= 0 && full.endsWith("}")) {
                    String num = full.substring(brace + 1, full.length() - 1).trim();
                    try {
                        int n = Integer.parseInt(num);
                        literal = t.readExactly(n);
                        String rest = t.readLine();
                        full = full + "\n<literal:" + n + ">" + (rest == null ? "" : rest);
                        if (rest != null && rest.trim().endsWith("}")
                                && rest.contains("{")) {
                            continue;
                        }
                    } catch (NumberFormatException ignored) {
                    }
                }
                break;
            }
            r.untagged.add(full);
            if (literal != null && full.toUpperCase(Locale.US).contains("FETCH")) {
                if (full.toUpperCase(Locale.US).contains("HEADER.FIELDS")) {
                    r.headerLiterals.add(new String(literal,
                            java.nio.charset.Charset.forName("ISO-8859-1")));
                } else {
                    FetchedMail fm = new FetchedMail();
                    fm.raw = literal;
                    fm.uid = parseUid(full);
                    r.fetched.add(fm);
                }
            }
        }
    }

    private static long parseUid(String fetchLine) {
        String up = fetchLine.toUpperCase(Locale.US);
        int i = up.indexOf("UID ");
        if (i < 0) return 0;
        int j = i + 4;
        long v = 0;
        boolean any = false;
        while (j < up.length() && Character.isDigit(up.charAt(j))) {
            v = v * 10 + (up.charAt(j) - '0');
            j++;
            any = true;
        }
        return any ? v : 0;
    }

    private MailTransport connectAndLogin() throws IOException {
        IOException last = null;
        for (Endpoint ep : endpoints()) {
            try {
                MailTransport t = connectAndLogin(ep);
                usedEndpoint = ep.key();
                return t;
            } catch (IOException e) {
                last = e;
                lastError = ep.key() + " " + e.getMessage();
            }
        }
        if (last != null) throw last;
        throw new ImapException("IMAP 连接失败");
    }

    private MailTransport connectAndLogin(Endpoint ep) throws IOException {
        MailTransport t = factory.connect(ep.host, ep.port, ep.security, timeoutMs);
        try {
            String greeting = t.readLine();
            boolean preauth = greeting != null && greeting.startsWith("* PREAUTH");
            if (greeting != null && greeting.startsWith("* BYE")) {
                throw new ImapException("IMAP 服务器拒绝连接: " + greeting);
            }
            if (Models.SEC_STARTTLS.equals(ep.security) && !preauth) {
                Response r = command(t, "STARTTLS");
                if (!"OK".equals(r.status)) {
                    throw new ImapException("IMAP STARTTLS 失败: " + r.text);
                }
                t.startTls(ep.host, timeoutMs);
            }
            if (!preauth) {
                Response r = command(t, "LOGIN " + quote(account.email)
                        + " " + quote(account.password));
                if (!"OK".equals(r.status)) {
                    // Some providers disable LOGIN and require AUTHENTICATE PLAIN.
                    String loginError = r.text;
                    if (!authenticatePlain(t)) {
                        throw new ImapException("IMAP 登录失败: " + loginError
                                + "（请确认已开启 IMAP 服务，密码处填授权码/应用专用密码）");
                    }
                }
            }
            // NetEase (163/126) rejects clients that do not send ID ("Unsafe Login").
            try {
                command(t, "ID (\"name\" \"MailNode\" \"version\" \"1.1\" \"vendor\" \"MailNode\""
                        + " \"support-email\" \"mailnode@localhost\")");
            } catch (Exception ignored) {
            }
            return t;
        } catch (IOException e) {
            t.close();
            throw e;
        }
    }

    private boolean authenticatePlain(MailTransport t) {
        try {
            String token = java.util.Base64.getEncoder().encodeToString(
                    ("\0" + account.email + "\0" + account.password)
                            .getBytes(MailTransport.UTF8));
            String tag = nextTag();
            t.writeLine(tag + " AUTHENTICATE PLAIN " + token);
            Response r = readResponse(t, tag);
            if ("+".equals(r.status)) {
                t.writeLine(token);
                r = readResponse(t, tag);
            }
            return "OK".equals(r.status);
        } catch (Exception e) {
            return false;
        }
    }

    private static class SelectInfo {
        int exists;
        long uidValidity;
    }

    private SelectInfo selectFolder(MailTransport t, String folder) throws IOException {
        Response r = command(t, "SELECT " + quote(folder));
        if (!"OK".equals(r.status)) {
            throw new ImapException("打开文件夹 " + folder + " 失败: " + r.text);
        }
        SelectInfo info = new SelectInfo();
        for (String line : r.untagged) {
            String up = line.toUpperCase(Locale.US);
            String[] parts = line.split("\\s+");
            if (parts.length >= 3 && "EXISTS".equalsIgnoreCase(parts[2])) {
                try { info.exists = Integer.parseInt(parts[1]); } catch (Exception ignored) {}
            }
            int i = up.indexOf("UIDVALIDITY");
            if (i >= 0) {
                String rest = up.substring(i + "UIDVALIDITY".length()).trim();
                StringBuilder num = new StringBuilder();
                for (int j = 0; j < rest.length() && Character.isDigit(rest.charAt(j)); j++) {
                    num.append(rest.charAt(j));
                }
                try { info.uidValidity = Long.parseLong(num.toString()); }
                catch (Exception ignored) {}
            }
        }
        return info;
    }

    private void logout(MailTransport t) {
        try { command(t, "LOGOUT"); } catch (Exception ignored) {}
        t.close();
    }

    /** Test IMAP LOGIN + SELECT. Returns inbox message count. */
    public int testLogin() throws IOException {
        MailTransport t = connectAndLogin();
        try {
            return selectFolder(t, "INBOX").exists;
        } finally {
            logout(t);
        }
    }

    public FetchResult fetchNew(long lastUid) throws IOException {
        return fetchNew(lastUid, 0);
    }

    /**
     * Fetch MailNode mails with UID > lastUid from INBOX.
     * QQ domains: SEARCH ALL incremental + HEADER.FIELDS filter (HEADER
     * SEARCH is unreliable on QQ). Others: HEADER search first, with
     * CHARSET and ALL+HEADER.FIELDS fallbacks on error/empty.
     */
    public FetchResult fetchNew(long lastUid, long knownUidValidity) throws IOException {
        return fetchFromFolder("INBOX", lastUid, knownUidValidity, true);
    }

    /** Fetch sync-record mails from a folder (SEARCH ALL + header filter). */
    public FetchResult fetchSyncFolder(String folder, long lastUid, long knownUidValidity)
            throws IOException {
        return fetchFromFolder(folder, lastUid, knownUidValidity, false);
    }

    private FetchResult fetchFromFolder(String folder, long lastUid,
                                        long knownUidValidity, boolean chat)
            throws IOException {
        MailTransport t = connectAndLogin();
        try {
            FetchResult result = new FetchResult();
            SelectInfo sel = selectFolder(t, folder);
            result.inboxExists = sel.exists;
            result.uidValidity = sel.uidValidity;
            long effectiveLastUid = lastUid;
            if (knownUidValidity != 0 && sel.uidValidity != 0
                    && knownUidValidity != sel.uidValidity) {
                // Mailbox was rebuilt: UIDs restarted, rescan from scratch
                // (message-id dedupe prevents duplicates).
                effectiveLastUid = 0;
            }
            result.newLastUid = effectiveLastUid;

            List<Long> uids = null;
            boolean qq = isQqDomain(account.email);
            if (chat && !qq) {
                Response search = command(t, "UID SEARCH HEADER X-MailNode \"1\"");
                if ("OK".equals(search.status)) {
                    uids = parseSearch(search);
                    result.usedHeaderSearch = true;
                    result.searchStrategy = "HEADER";
                }
                if (uids == null || uids.isEmpty()) {
                    Response cs = command(t,
                            "UID SEARCH CHARSET UTF-8 HEADER X-MailNode \"1\"");
                    if ("OK".equals(cs.status)) {
                        List<Long> csUids = parseSearch(cs);
                        if (!csUids.isEmpty()) {
                            uids = csUids;
                            result.usedHeaderSearch = true;
                            result.searchStrategy = "CHARSET-HEADER";
                        }
                    }
                }
                if (uids != null && !uids.isEmpty()) {
                    fetchFull(t, result, uids, effectiveLastUid, 100);
                    return result;
                }
                // Empty/error HEADER result is NOT trusted: fall through to
                // ALL + HEADER.FIELDS verification below.
                result.searchStrategy = "ALL+HEADER.FIELDS(HEADER为空兜底)";
            } else {
                result.searchStrategy = qq && chat
                        ? "ALL+HEADER.FIELDS(QQ策略)" : "ALL+HEADER.FIELDS";
            }

            Response all = command(t, "UID SEARCH ALL");
            if (!"OK".equals(all.status)) {
                throw new ImapException("IMAP 搜索失败: " + all.text);
            }
            uids = parseSearch(all);
            result.usedHeaderSearch = false;
            fetchFiltered(t, result, uids, effectiveLastUid, chat);
            return result;
        } finally {
            logout(t);
        }
    }

    /** Fetch full bodies for candidate UIDs (HEADER-search path). */
    private void fetchFull(MailTransport t, FetchResult result, List<Long> uids,
                           long lastUid, int cap) throws IOException {
        Collections.sort(uids);
        List<Long> candidates = new ArrayList<Long>();
        for (Long u : uids) if (u > lastUid) candidates.add(u);
        if (lastUid == 0 && candidates.size() > cap) {
            candidates = new ArrayList<Long>(
                    candidates.subList(candidates.size() - cap, candidates.size()));
            if (!uids.isEmpty()) result.newLastUid = uids.get(uids.size() - 1);
        } else if (candidates.size() > 200) {
            candidates = new ArrayList<Long>(candidates.subList(0, 200));
        }
        for (Long uid : candidates) {
            FetchedMail fm = fetchOne(t, uid);
            if (fm != null) result.mails.add(fm);
            if (uid > result.newLastUid) result.newLastUid = uid;
        }
    }

    /**
     * ALL-search path: for each new UID first pull only the marker headers;
     * download the full body only for MailNode (or sync) mail, so ordinary
     * inbox mail is never downloaded in full.
     */
    private void fetchFiltered(MailTransport t, FetchResult result, List<Long> uids,
                               long lastUid, boolean chat) throws IOException {
        Collections.sort(uids);
        List<Long> candidates = new ArrayList<Long>();
        for (Long u : uids) if (u > lastUid) candidates.add(u);
        int cap = 200;
        if (lastUid == 0 && candidates.size() > cap) {
            candidates = new ArrayList<Long>(
                    candidates.subList(candidates.size() - cap, candidates.size()));
            if (!uids.isEmpty()) result.newLastUid = uids.get(uids.size() - 1);
        } else if (candidates.size() > 500) {
            candidates = new ArrayList<Long>(candidates.subList(0, 500));
        }
        for (Long uid : candidates) {
            String headers = fetchHeaderFields(t, uid);
            boolean wanted;
            if (headers == null) {
                // HEADER.FIELDS unsupported: fetch full and let the parser filter.
                wanted = true;
            } else {
                String up = headers.toUpperCase(Locale.US);
                wanted = chat
                        ? (up.contains("X-MAILNODE:") || up.contains("[MAILNODE]"))
                        : up.contains("X-MAILNODE-SYNC:");
            }
            if (wanted) {
                FetchedMail fm = fetchOne(t, uid);
                if (fm != null) result.mails.add(fm);
            }
            if (uid > result.newLastUid) result.newLastUid = uid;
        }
    }

    private String fetchHeaderFields(MailTransport t, long uid) throws IOException {
        Response f = command(t, "UID FETCH " + uid
                + " (BODY.PEEK[HEADER.FIELDS (X-MAILNODE X-MAILNODE-SYNC SUBJECT FROM)])");
        if (!"OK".equals(f.status)) return null;
        if (!f.headerLiterals.isEmpty()) return f.headerLiterals.get(0);
        // Some servers return the header block as a plain literal.
        if (!f.fetched.isEmpty()) {
            return new String(f.fetched.get(0).raw,
                    java.nio.charset.Charset.forName("ISO-8859-1"));
        }
        return "";
    }

    private FetchedMail fetchOne(MailTransport t, long uid) throws IOException {
        Response f = command(t, "UID FETCH " + uid + " (BODY.PEEK[])");
        if (!"OK".equals(f.status) || f.fetched.isEmpty()) {
            // Fallback item name some servers prefer.
            f = command(t, "UID FETCH " + uid + " (RFC822)");
        }
        if ("OK".equals(f.status) && !f.fetched.isEmpty()) {
            FetchedMail fm = f.fetched.get(0);
            if (fm.uid == 0) fm.uid = uid;
            return fm;
        }
        return null;
    }

    private List<Long> parseSearch(Response r) {
        List<Long> out = new ArrayList<Long>();
        for (String line : r.untagged) {
            String up = line.toUpperCase(Locale.US);
            int i = up.indexOf("* SEARCH");
            if (i >= 0) {
                String rest = line.substring(i + 8).trim();
                if (rest.length() == 0) continue;
                for (String tok : rest.split("\\s+")) {
                    try { out.add(Long.parseLong(tok)); } catch (Exception ignored) {}
                }
            }
        }
        return out;
    }

    /** LIST all folders (for junk-folder discovery + diagnostics). */
    public List<String> listFolders() throws IOException {
        MailTransport t = connectAndLogin();
        try {
            Response r = command(t, "LIST \"\" \"*\"");
            List<String> out = new ArrayList<String>();
            for (String line : r.untagged) {
                // * LIST (\HasNoChildren) "/" "INBOX"  |  * LIST (...) NIL INBOX
                String name = parseListName(line);
                if (name.length() > 0) out.add(name);
            }
            return out;
        } finally {
            logout(t);
        }
    }

    static String parseListName(String line) {
        // Last quoted string wins; otherwise last token.
        int lastQuote = line.lastIndexOf('"');
        if (lastQuote > 0) {
            int firstQuote = line.lastIndexOf('"', lastQuote - 1);
            if (firstQuote >= 0) return line.substring(firstQuote + 1, lastQuote);
        }
        String[] parts = line.trim().split("\\s+");
        return parts.length > 0 ? parts[parts.length - 1] : "";
    }

    public static boolean isJunkFolder(String name) {
        String n = name.toLowerCase(Locale.US);
        return n.contains("junk") || n.contains("spam") || name.contains("垃圾")
                || n.contains("bulk");
    }

    /** Fetch MailNode mail from a junk/spam folder (QQ may file it there). */
    public FetchResult fetchJunkFolder(String folder, long lastUid, long knownUidValidity)
            throws IOException {
        return fetchFromFolder(folder, lastUid, knownUidValidity, true);
    }

    /**
     * Receive diagnostics: per-folder counts and both SEARCH strategies'
     * result counts in INBOX, with raw server status text. Never throws;
     * failures are reported inside the returned text.
     */
    public String diagnoseReceive() {
        StringBuilder sb = new StringBuilder();
        MailTransport t = null;
        try {
            t = connectAndLogin();
            sb.append("IMAP 登录成功，端点 ").append(usedEndpoint).append("\n");
            List<String> folders = new ArrayList<String>();
            try {
                Response lr = command(t, "LIST \"\" \"*\"");
                for (String line : lr.untagged) {
                    String name = parseListName(line);
                    if (name.length() > 0) folders.add(name);
                }
            } catch (Exception e) {
                sb.append("LIST 文件夹失败: ").append(e.getMessage()).append("\n");
            }
            if (folders.isEmpty()) folders.add("INBOX");
            for (String folder : folders) {
                try {
                    SelectInfo sel = selectFolder(t, folder);
                    sb.append("文件夹 ").append(folder)
                            .append(": 共 ").append(sel.exists).append(" 封")
                            .append("，UIDVALIDITY=").append(sel.uidValidity);
                    Response header = command(t, "UID SEARCH HEADER X-MailNode \"1\"");
                    sb.append("，HEADER搜索=").append("OK".equals(header.status)
                            ? String.valueOf(parseSearch(header).size())
                            : header.status + " " + header.text);
                    Response all = command(t, "UID SEARCH ALL");
                    List<Long> allUids = "OK".equals(all.status)
                            ? parseSearch(all) : new ArrayList<Long>();
                    sb.append("，ALL搜索=").append(allUids.size());
                    if (!allUids.isEmpty()) {
                        sb.append("，最大UID=").append(allUids.get(allUids.size() - 1));
                    }
                    if (isJunkFolder(folder)) sb.append(" [垃圾箱类文件夹，会一并收取]");
                    sb.append("\n");
                } catch (Exception e) {
                    sb.append("文件夹 ").append(folder).append(" 检查失败: ")
                            .append(e.getMessage()).append("\n");
                }
            }
        } catch (Exception e) {
            sb.append("IMAP 收信诊断失败: ").append(e.getMessage()).append("\n");
            if (lastError.length() > 0) sb.append("端点详情: ").append(lastError).append("\n");
        } finally {
            if (t != null) logout(t);
        }
        return sb.toString();
    }

    // ---- sync folder ----

    /** CREATE folder if missing. Returns true if the folder is usable. */
    public boolean ensureFolder(String folder) {
        MailTransport t = null;
        try {
            t = connectAndLogin();
            Response r = command(t, "CREATE " + quote(folder));
            if ("OK".equals(r.status)) return true;
            // Already exists is fine; verify by SELECT.
            try {
                selectFolder(t, folder);
                return true;
            } catch (Exception e) {
                lastError = "CREATE " + folder + " 失败: " + r.text;
                return false;
            }
        } catch (Exception e) {
            lastError = e.getMessage();
            return false;
        } finally {
            if (t != null) logout(t);
        }
    }

    /** APPEND a raw message to a folder. Throws with server error text. */
    public void append(String folder, String rawMessage) throws IOException {
        MailTransport t = connectAndLogin();
        try {
            byte[] data = rawMessage.getBytes(MailTransport.UTF8);
            String tag = nextTag();
            t.writeLine(tag + " APPEND " + quote(folder) + " (\\Seen) {" + data.length + "}");
            Response cont = readResponse(t, tag);
            if (!"+".equals(cont.status) && !"OK".equals(cont.status)) {
                throw new ImapException("APPEND 到 " + folder + " 失败: " + cont.text);
            }
            if ("+".equals(cont.status)) {
                t.write(data);
                t.writeLine("");
                Response r = readResponse(t, tag);
                if (!"OK".equals(r.status)) {
                    throw new ImapException("APPEND 到 " + folder + " 失败: " + r.text);
                }
            }
        } finally {
            logout(t);
        }
    }
}
