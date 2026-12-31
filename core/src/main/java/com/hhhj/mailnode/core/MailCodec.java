package com.hhhj.mailnode.core;

import java.io.ByteArrayOutputStream;
import java.nio.charset.Charset;
import java.text.SimpleDateFormat;
import java.util.ArrayList;
import java.util.Date;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.TimeZone;

/** RFC 5322 / MIME encoding & parsing for MailNode chat emails. */
public final class MailCodec {
    private MailCodec() {}

    public static final Charset UTF8 = Charset.forName("UTF-8");
    public static final String FOOTER_MARKER = "\n\n-- \n由邮聊 MailNode 发送（无中心服务器，邮件即消息）";

    public static class ParsedMail {
        public Map<String, String> headers = new LinkedHashMap<String, String>();
        public String fromEmail = "";
        public String fromNickname = "";
        public String toEmail = "";
        public String subject = "";
        public String bodyText = "";
        public boolean isMailNode = false;
        public String messageId = "";
        public long timestamp = 0;
        public String publicKey = "";
        public String signature = "";
        public boolean isSync = false;
        public String syncPayload = ""; // decoded JSON for sync mails
    }

    // ---------- encoding ----------

    /** RFC 2047 encoded-word for a header value containing non-ASCII. */
    public static String encodeHeaderWord(String value) {
        if (value == null) return "";
        boolean ascii = true;
        for (int i = 0; i < value.length(); i++) {
            char c = value.charAt(i);
            if (c < 32 || c > 126) { ascii = false; break; }
        }
        if (ascii) return value;
        String b64 = java.util.Base64.getEncoder().encodeToString(value.getBytes(UTF8));
        // Split into <=60 char encoded-words separated by folding whitespace.
        StringBuilder sb = new StringBuilder();
        int pos = 0;
        while (pos < b64.length()) {
            int end = Math.min(pos + 60, b64.length());
            if (sb.length() > 0) sb.append("\r\n ");
            sb.append("=?UTF-8?B?").append(b64.substring(pos, end)).append("?=");
            pos = end;
        }
        return sb.toString();
    }

    public static String decodeHeaderWords(String value) {
        if (value == null) return "";
        StringBuilder out = new StringBuilder();
        int i = 0;
        while (i < value.length()) {
            int start = value.indexOf("=?", i);
            if (start < 0) { out.append(value.substring(i)); break; }
            int q1 = value.indexOf('?', start + 2);
            int q2 = q1 < 0 ? -1 : value.indexOf('?', q1 + 1);
            int end = q2 < 0 ? -1 : value.indexOf("?=", q2 + 1);
            if (q1 < 0 || q2 < 0 || end < 0) { out.append(value.substring(i)); break; }
            String between = value.substring(i, start);
            // Whitespace between adjacent encoded-words is dropped (RFC 2047).
            if (!(out.length() > 0 && between.trim().length() == 0 && i > 0)) {
                out.append(between);
            }
            String charset = value.substring(start + 2, q1);
            String enc = value.substring(q1 + 1, q2);
            String data = value.substring(q2 + 1, end);
            try {
                byte[] bytes;
                if ("B".equalsIgnoreCase(enc)) {
                    bytes = java.util.Base64.getMimeDecoder().decode(data);
                } else {
                    bytes = decodeQuotedPrintable(data.replace('_', ' ').getBytes(UTF8));
                }
                out.append(new String(bytes, charsetFor(charset)));
            } catch (Exception e) {
                out.append(value.substring(start, end + 2));
            }
            i = end + 2;
        }
        return out.toString().trim();
    }

    static Charset charsetFor(String name) {
        if (name == null) return UTF8;
        try {
            return Charset.forName(name.trim());
        } catch (Exception e) {
            return UTF8;
        }
    }

    public static byte[] decodeQuotedPrintable(byte[] in) {
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        for (int i = 0; i < in.length; i++) {
            byte b = in[i];
            if (b == '=' && i + 2 < in.length
                    && isHex(in[i + 1]) && isHex(in[i + 2])) {
                out.write((hexVal(in[i + 1]) << 4) + hexVal(in[i + 2]));
                i += 2;
            } else if (b == '=' && i + 2 < in.length && in[i + 1] == '\r' && in[i + 2] == '\n') {
                i += 2; // soft line break
            } else if (b == '=' && i + 1 < in.length && in[i + 1] == '\n') {
                i += 1;
            } else {
                out.write(b);
            }
        }
        return out.toByteArray();
    }

    private static boolean isHex(byte b) {
        return (b >= '0' && b <= '9') || (b >= 'A' && b <= 'F') || (b >= 'a' && b <= 'f');
    }

    private static int hexVal(byte b) {
        if (b >= '0' && b <= '9') return b - '0';
        if (b >= 'A' && b <= 'F') return b - 'A' + 10;
        return b - 'a' + 10;
    }

    static String base64Wrap(byte[] data) {
        String b64 = java.util.Base64.getEncoder().encodeToString(data);
        StringBuilder sb = new StringBuilder();
        for (int i = 0; i < b64.length(); i += 76) {
            if (i > 0) sb.append("\r\n");
            sb.append(b64.substring(i, Math.min(i + 76, b64.length())));
        }
        return sb.toString();
    }

    static String foldLongHeader(String name, String value) {
        // Fold long ASCII values (keys/signatures) at 72 chars.
        if (name.length() + 2 + value.length() <= 78) return name + ": " + value;
        StringBuilder sb = new StringBuilder();
        sb.append(name).append(": ");
        int pos = 0;
        int first = 72 - name.length() - 2;
        if (first < 10) first = 10;
        sb.append(value.substring(0, Math.min(first, value.length())));
        pos = Math.min(first, value.length());
        while (pos < value.length()) {
            int end = Math.min(pos + 72, value.length());
            sb.append("\r\n ").append(value.substring(pos, end));
            pos = end;
        }
        return sb.toString();
    }

    /** Build a complete RFC 5322 message for a chat message. */
    public static String buildEmail(Models.Account from, String toEmail, Models.Message msg,
                                    String publicKeyB64, String signatureB64) {
        String nickname = from.nickname != null && from.nickname.length() > 0
                ? from.nickname : from.email;
        SimpleDateFormat df = new SimpleDateFormat("EEE, dd MMM yyyy HH:mm:ss Z", Locale.US);
        df.setTimeZone(TimeZone.getDefault());
        StringBuilder sb = new StringBuilder();
        sb.append("From: ").append(encodeHeaderWord(nickname))
                .append(" <").append(from.email).append(">\r\n");
        sb.append("To: <").append(toEmail).append(">\r\n");
        sb.append("Subject: ").append(encodeHeaderWord("[MailNode] " + nickname + " 的消息")).append("\r\n");
        sb.append("Date: ").append(df.format(new Date(msg.timestamp))).append("\r\n");
        String midDomain = ProviderPresets.domainOf(from.email);
        sb.append("Message-ID: <").append(msg.id).append("@")
                .append(midDomain.length() > 0 ? midDomain : "mailnode").append(">\r\n");
        sb.append("MIME-Version: 1.0\r\n");
        sb.append("Content-Type: text/plain; charset=UTF-8\r\n");
        sb.append("Content-Transfer-Encoding: base64\r\n");
        sb.append("X-Mailer: MailNode 1.1\r\n");
        sb.append("X-MailNode: 1\r\n");
        sb.append("X-MailNode-Version: 1.1\r\n");
        sb.append("X-MailNode-Id: ").append(msg.id).append("\r\n");
        sb.append("X-MailNode-Type: chat\r\n");
        sb.append("X-MailNode-Timestamp: ").append(msg.timestamp).append("\r\n");
        sb.append("X-MailNode-From-Nickname: ").append(encodeHeaderWord(nickname)).append("\r\n");
        if (publicKeyB64 != null && publicKeyB64.length() > 0) {
            sb.append(foldLongHeader("X-MailNode-PubKey", publicKeyB64)).append("\r\n");
        }
        if (signatureB64 != null && signatureB64.length() > 0) {
            sb.append(foldLongHeader("X-MailNode-Signature", signatureB64)).append("\r\n");
        }
        sb.append("\r\n");
        String body = msg.body + FOOTER_MARKER + "\r\n";
        sb.append(base64Wrap(body.getBytes(UTF8))).append("\r\n");
        return sb.toString();
    }

    /** Build a sync-record email (to self, or APPENDed to MailNodeSync). */
    public static String buildSyncEmail(Models.Account from, String jsonPayload) {
        SimpleDateFormat df = new SimpleDateFormat("EEE, dd MMM yyyy HH:mm:ss Z", Locale.US);
        df.setTimeZone(TimeZone.getDefault());
        StringBuilder sb = new StringBuilder();
        sb.append("From: <").append(from.email).append(">\r\n");
        sb.append("To: <").append(from.email).append(">\r\n");
        sb.append("Subject: [MailNodeSync] sync\r\n");
        sb.append("Date: ").append(df.format(new Date())).append("\r\n");
        String midDomain = ProviderPresets.domainOf(from.email);
        sb.append("Message-ID: <sync-").append(System.currentTimeMillis())
                .append("-").append(Integer.toHexString(jsonPayload.hashCode()))
                .append("@").append(midDomain.length() > 0 ? midDomain : "mailnode")
                .append(">\r\n");
        sb.append("MIME-Version: 1.0\r\n");
        sb.append("Content-Type: text/plain; charset=UTF-8\r\n");
        sb.append("Content-Transfer-Encoding: base64\r\n");
        sb.append("X-Mailer: MailNode 1.1\r\n");
        sb.append("X-MailNode: 1\r\n");
        sb.append("X-MailNode-Sync: 1\r\n");
        sb.append("X-MailNode-Type: sync\r\n");
        sb.append("\r\n");
        sb.append(base64Wrap(jsonPayload.getBytes(UTF8))).append("\r\n");
        return sb.toString();
    }

    // ---------- parsing ----------

    public static ParsedMail parse(byte[] raw) {
        ParsedMail pm = new ParsedMail();
        int split = indexOfHeaderEnd(raw);
        byte[] headBytes = split < 0 ? raw : slice(raw, 0, split);
        byte[] bodyBytes = split < 0 ? new byte[0] : slice(raw, split, raw.length);
        // Headers are ASCII/encoded-word; decode as ISO-8859-1 to preserve bytes.
        String head = new String(headBytes, Charset.forName("ISO-8859-1"));
        pm.headers = parseHeaders(head);

        String from = header(pm, "from");
        pm.fromEmail = extractEmail(from);
        pm.fromNickname = decodeHeaderWords(extractDisplayName(from));
        String nickHeader = header(pm, "x-mailnode-from-nickname");
        if (nickHeader.length() > 0) pm.fromNickname = decodeHeaderWords(nickHeader);
        pm.toEmail = extractEmail(header(pm, "to"));
        pm.subject = decodeHeaderWords(header(pm, "subject"));
        pm.isMailNode = "1".equals(header(pm, "x-mailnode").trim())
                || pm.subject.startsWith("[MailNode]");
        pm.messageId = header(pm, "x-mailnode-id").trim();
        if (pm.messageId.length() == 0) {
            String mid = header(pm, "message-id").trim();
            if (mid.startsWith("<") && mid.endsWith(">")) mid = mid.substring(1, mid.length() - 1);
            int at = mid.indexOf('@');
            pm.messageId = at > 0 ? mid.substring(0, at) : mid;
        }
        try {
            pm.timestamp = Long.parseLong(header(pm, "x-mailnode-timestamp").trim());
        } catch (Exception ignored) {
            pm.timestamp = parseDate(header(pm, "date"));
        }
        pm.isSync = "1".equals(header(pm, "x-mailnode-sync").trim())
                || "sync".equalsIgnoreCase(header(pm, "x-mailnode-type").trim())
                || pm.subject.startsWith("[MailNodeSync]");
        pm.publicKey = header(pm, "x-mailnode-pubkey").replaceAll("\\s", "");
        pm.signature = header(pm, "x-mailnode-signature").replaceAll("\\s", "");
        pm.bodyText = extractTextPlain(pm.headers, bodyBytes);
        int footer = pm.bodyText.indexOf(FOOTER_MARKER.trim());
        if (footer >= 0) {
            pm.bodyText = pm.bodyText.substring(0, footer).replaceAll("\\s+$", "");
        } else {
            pm.bodyText = pm.bodyText.replaceAll("\\s+$", "");
        }
        if (pm.isSync) {
            // Sync payload is Base64(JSON) in the body (already MIME-decoded
            // once above if the mail itself was base64; accept both forms).
            String candidate = pm.bodyText.trim();
            if (candidate.startsWith("{") || candidate.startsWith("[")) {
                pm.syncPayload = candidate;
            } else {
                try {
                    pm.syncPayload = new String(java.util.Base64.getMimeDecoder()
                            .decode(candidate), UTF8);
                } catch (Exception e) {
                    pm.syncPayload = candidate;
                }
            }
        }
        return pm;
    }

    static Map<String, String> parseHeaders(String head) {
        Map<String, String> map = new LinkedHashMap<String, String>();
        String[] lines = head.split("\r\n|\n", -1);
        String currentName = null;
        StringBuilder currentValue = null;
        for (String line : lines) {
            if (line.length() == 0) continue;
            if ((line.charAt(0) == ' ' || line.charAt(0) == '\t') && currentName != null) {
                currentValue.append(' ').append(line.trim());
                continue;
            }
            if (currentName != null) map.put(currentName, currentValue.toString().trim());
            int colon = line.indexOf(':');
            if (colon < 0) { currentName = null; currentValue = null; continue; }
            currentName = line.substring(0, colon).trim().toLowerCase(Locale.US);
            currentValue = new StringBuilder(line.substring(colon + 1).trim());
        }
        if (currentName != null) map.put(currentName, currentValue.toString().trim());
        return map;
    }

    private static String header(ParsedMail pm, String name) {
        String v = pm.headers.get(name);
        return v == null ? "" : v;
    }

    private static int indexOfHeaderEnd(byte[] raw) {
        for (int i = 0; i + 3 < raw.length; i++) {
            if (raw[i] == '\r' && raw[i + 1] == '\n' && raw[i + 2] == '\r' && raw[i + 3] == '\n') {
                return i + 4;
            }
        }
        for (int i = 0; i + 1 < raw.length; i++) {
            if (raw[i] == '\n' && raw[i + 1] == '\n') return i + 2;
        }
        return -1;
    }

    private static byte[] slice(byte[] a, int from, int to) {
        byte[] out = new byte[Math.max(0, to - from)];
        System.arraycopy(a, from, out, 0, out.length);
        return out;
    }

    public static String extractEmail(String value) {
        if (value == null) return "";
        int lt = value.indexOf('<');
        int gt = value.indexOf('>', lt + 1);
        if (lt >= 0 && gt > lt) return value.substring(lt + 1, gt).trim().toLowerCase();
        String v = value.trim();
        // bare address possibly among other text
        for (String tok : v.split("[\\s,;]+")) {
            if (tok.indexOf('@') > 0) return tok.replaceAll("[<>\"']", "").toLowerCase();
        }
        return v.toLowerCase();
    }

    private static String extractDisplayName(String value) {
        if (value == null) return "";
        int lt = value.indexOf('<');
        String name = lt > 0 ? value.substring(0, lt).trim() : "";
        if (name.startsWith("\"") && name.endsWith("\"") && name.length() >= 2) {
            name = name.substring(1, name.length() - 1);
        }
        return name;
    }

    private static long parseDate(String date) {
        if (date == null || date.length() == 0) return System.currentTimeMillis();
        String[] patterns = {
                "EEE, dd MMM yyyy HH:mm:ss Z",
                "EEE, dd MMM yyyy HH:mm:ss zzz",
                "dd MMM yyyy HH:mm:ss Z"
        };
        String cleaned = date.replaceAll("\\(.*?\\)", "").trim();
        for (String p : patterns) {
            try {
                SimpleDateFormat df = new SimpleDateFormat(p, Locale.US);
                return df.parse(cleaned).getTime();
            } catch (Exception ignored) {
            }
        }
        return System.currentTimeMillis();
    }

    /** Extract text/plain from a (possibly multipart) body. */
    static String extractTextPlain(Map<String, String> headers, byte[] body) {
        String contentType = headers.get("content-type");
        if (contentType == null) contentType = "text/plain";
        String ctLower = contentType.toLowerCase(Locale.US);
        if (ctLower.startsWith("multipart/")) {
            String boundary = param(contentType, "boundary");
            if (boundary.length() > 0) {
                List<byte[]> parts = splitMultipart(body, boundary);
                String htmlFallback = null;
                for (byte[] part : parts) {
                    int split = indexOfHeaderEnd(part);
                    if (split < 0) continue;
                    Map<String, String> ph = parseHeaders(
                            new String(slice(part, 0, split), Charset.forName("ISO-8859-1")));
                    byte[] pb = slice(part, split, part.length);
                    String pct = ph.get("content-type");
                    if (pct == null) pct = "text/plain";
                    if (pct.toLowerCase(Locale.US).startsWith("multipart/")) {
                        String nested = extractTextPlain(ph, pb);
                        if (nested.length() > 0) return nested;
                    } else if (pct.toLowerCase(Locale.US).startsWith("text/plain")) {
                        return decodeBody(ph, pb);
                    } else if (pct.toLowerCase(Locale.US).startsWith("text/html")) {
                        htmlFallback = stripHtml(decodeBody(ph, pb));
                    }
                }
                return htmlFallback == null ? "" : htmlFallback;
            }
        }
        if (ctLower.startsWith("text/html")) return stripHtml(decodeBody(headers, body));
        return decodeBody(headers, body);
    }

    private static String decodeBody(Map<String, String> headers, byte[] body) {
        String enc = headers.get("content-transfer-encoding");
        if (enc == null) enc = "";
        enc = enc.trim().toLowerCase(Locale.US);
        byte[] decoded;
        if ("base64".equals(enc)) {
            try {
                decoded = java.util.Base64.getMimeDecoder().decode(body);
            } catch (Exception e) {
                decoded = body;
            }
        } else if ("quoted-printable".equals(enc)) {
            decoded = decodeQuotedPrintable(body);
        } else {
            decoded = body;
        }
        String charset = param(headers.get("content-type"), "charset");
        return new String(decoded, charsetFor(charset.length() == 0 ? "UTF-8" : charset));
    }

    private static String param(String headerValue, String name) {
        if (headerValue == null) return "";
        String[] parts = headerValue.split(";");
        for (String part : parts) {
            String p = part.trim();
            if (p.toLowerCase(Locale.US).startsWith(name.toLowerCase(Locale.US) + "=")) {
                String v = p.substring(name.length() + 1).trim();
                if (v.startsWith("\"") && v.endsWith("\"") && v.length() >= 2) {
                    v = v.substring(1, v.length() - 1);
                }
                return v;
            }
        }
        return "";
    }

    private static List<byte[]> splitMultipart(byte[] body, String boundary) {
        List<byte[]> parts = new ArrayList<byte[]>();
        String text = new String(body, Charset.forName("ISO-8859-1"));
        String marker = "--" + boundary;
        int idx = 0;
        while (true) {
            int start = text.indexOf(marker, idx);
            if (start < 0) break;
            int afterMarker = start + marker.length();
            if (text.startsWith("--", afterMarker)) break; // closing boundary
            int lineEnd = text.indexOf('\n', afterMarker);
            if (lineEnd < 0) break;
            int partStart = lineEnd + 1;
            int next = text.indexOf("\n" + marker, partStart);
            int partEnd = next < 0 ? text.length() : next + 1;
            // Trim trailing CRLF that belongs to the boundary delimiter.
            String part = text.substring(partStart, partEnd);
            if (part.endsWith("\r\n")) part = part.substring(0, part.length() - 2);
            else if (part.endsWith("\n")) part = part.substring(0, part.length() - 1);
            parts.add(part.getBytes(Charset.forName("ISO-8859-1")));
            idx = partStart;
        }
        return parts;
    }

    private static String stripHtml(String html) {
        String s = html.replaceAll("(?is)<br\\s*/?>", "\n")
                .replaceAll("(?is)</p>", "\n")
                .replaceAll("(?is)<[^>]+>", "")
                .replace("&nbsp;", " ")
                .replace("&lt;", "<")
                .replace("&gt;", ">")
                .replace("&quot;", "\"")
                .replace("&#39;", "'")
                .replace("&amp;", "&");
        return s.trim();
    }
}
