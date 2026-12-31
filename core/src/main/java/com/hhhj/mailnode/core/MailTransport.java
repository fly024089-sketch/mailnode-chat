package com.hhhj.mailnode.core;

import java.io.BufferedInputStream;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.InetSocketAddress;
import java.net.Socket;
import java.nio.charset.Charset;
import javax.net.ssl.SSLSocket;
import javax.net.ssl.SSLSocketFactory;

/** Shared socket plumbing for SMTP/IMAP (SSL / STARTTLS / plain for tests). */
public class MailTransport {
    static final Charset UTF8 = Charset.forName("UTF-8");
    static final Charset ASCII = Charset.forName("ISO-8859-1");

    /**
     * Creates a transport. The default opens a real TCP/TLS socket; tests
     * inject in-memory pipes so the exact SMTP/IMAP protocol code runs
     * without a network.
     */
    public interface Factory {
        MailTransport connect(String host, int port, String security, int timeoutMs)
                throws IOException;
    }

    public static final Factory SOCKET_FACTORY = new Factory() {
        public MailTransport connect(String host, int port, String security, int timeoutMs)
                throws IOException {
            return MailTransport.connect(host, port, security, timeoutMs);
        }
    };

    Socket socket;
    InputStream in;
    OutputStream out;

    public MailTransport() {}

    public MailTransport(InputStream in, OutputStream out) {
        this.in = new BufferedInputStream(in);
        this.out = out;
    }

    static MailTransport connect(String host, int port, String security, int timeoutMs)
            throws IOException {
        MailTransport t = new MailTransport();
        if (Models.SEC_SSL.equals(security)) {
            SSLSocketFactory f = (SSLSocketFactory) SSLSocketFactory.getDefault();
            SSLSocket s = (SSLSocket) f.createSocket();
            s.connect(new InetSocketAddress(host, port), timeoutMs);
            s.setSoTimeout(timeoutMs);
            enableHostnameVerification(s, host);
            s.startHandshake();
            t.socket = s;
        } else {
            Socket s = new Socket();
            s.connect(new InetSocketAddress(host, port), timeoutMs);
            s.setSoTimeout(timeoutMs);
            t.socket = s;
        }
        t.in = new BufferedInputStream(t.socket.getInputStream());
        t.out = t.socket.getOutputStream();
        return t;
    }

    private static void enableHostnameVerification(SSLSocket s, String host) {
        try {
            // Explicit TLS 1.2+ (Android defaults vary by version; QQ/Gmail
            // reject TLS 1.0/1.1).
            java.util.List<String> protocols = new java.util.ArrayList<String>();
            for (String p : s.getSupportedProtocols()) {
                if ("TLSv1.2".equals(p) || "TLSv1.3".equals(p)) protocols.add(p);
            }
            if (!protocols.isEmpty()) {
                s.setEnabledProtocols(protocols.toArray(new String[0]));
            }
        } catch (Exception ignored) {
        }
        try {
            javax.net.ssl.SSLParameters params = s.getSSLParameters();
            params.setEndpointIdentificationAlgorithm("HTTPS");
            params.setServerNames(java.util.Collections.singletonList(
                    new javax.net.ssl.SNIHostName(host)));
            s.setSSLParameters(params);
        } catch (Exception ignored) {
            // Older runtimes: certificate chain is still validated by default.
        }
    }

    boolean isPipe() { return socket == null; }

    void startTls(String host, int timeoutMs) throws IOException {
        if (socket == null) {
            // In-memory test transport: the pipe is already a private channel,
            // so the STARTTLS upgrade is a no-op and protocol code is unchanged.
            return;
        }
        SSLSocketFactory f = (SSLSocketFactory) SSLSocketFactory.getDefault();
        SSLSocket s = (SSLSocket) f.createSocket(socket, host, socket.getPort(), true);
        s.setSoTimeout(timeoutMs);
        enableHostnameVerification(s, host);
        s.startHandshake();
        socket = s;
        in = new BufferedInputStream(s.getInputStream());
        out = s.getOutputStream();
    }

    /** Read one CRLF/LF-terminated line without terminator. Null on EOF. */
    String readLine() throws IOException {
        ByteArrayOutputStream bos = new ByteArrayOutputStream();
        int b;
        boolean any = false;
        while ((b = in.read()) >= 0) {
            any = true;
            if (b == '\n') break;
            if (b != '\r') bos.write(b);
        }
        if (!any && bos.size() == 0) return null;
        return new String(bos.toByteArray(), ASCII);
    }

    byte[] readExactly(int n) throws IOException {
        byte[] buf = new byte[n];
        int off = 0;
        while (off < n) {
            int r = in.read(buf, off, n - off);
            if (r < 0) throw new IOException("连接提前关闭（期望 " + n + " 字节，已读 " + off + "）");
            off += r;
        }
        return buf;
    }

    void writeLine(String line) throws IOException {
        out.write(line.getBytes(UTF8));
        out.write('\r');
        out.write('\n');
        out.flush();
    }

    void write(byte[] data) throws IOException {
        out.write(data);
        out.flush();
    }

    void close() {
        try { if (socket != null) socket.close(); } catch (Exception ignored) {}
        try { if (in != null) in.close(); } catch (Exception ignored) {}
        try { if (out != null) out.close(); } catch (Exception ignored) {}
    }
}
