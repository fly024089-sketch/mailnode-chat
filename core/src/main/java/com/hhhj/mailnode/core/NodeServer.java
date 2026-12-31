package com.hhhj.mailnode.core;

import java.io.BufferedInputStream;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.InetSocketAddress;
import java.net.ServerSocket;
import java.net.Socket;
import java.nio.charset.Charset;
import java.util.LinkedHashMap;
import java.util.Map;

/**
 * Embedded node server: every installed client is also a server.
 *   GET  /health  -> {"ok":true,...}
 *   GET  /info    -> {"email","nickname","publicKey","version","port"}
 *   POST /message -> signed chat message JSON, verified by the engine
 */
public class NodeServer {
    public interface Handler {
        Map<String, Object> info();
        /** Return null on accept, or an error string to reject with HTTP 403. */
        String onMessage(Map<String, Object> msg, String remoteHost);
        /** Anti-entropy sync envelope; null on accept. */
        String onSync(Map<String, Object> msg, String remoteHost);
    }

    private static final Charset UTF8 = Charset.forName("UTF-8");
    private final int requestedPort;
    private final Handler handler;
    private ServerSocket server;
    private Thread thread;
    private volatile boolean running = false;

    public NodeServer(int port, Handler handler) {
        this.requestedPort = port;
        this.handler = handler;
    }

    public synchronized void start() throws IOException {
        if (running) return;
        server = new ServerSocket();
        server.setReuseAddress(true);
        server.bind(new InetSocketAddress(requestedPort));
        running = true;
        thread = new Thread(new Runnable() {
            public void run() { acceptLoop(); }
        }, "mailnode-node-server");
        thread.setDaemon(true);
        thread.start();
    }

    public synchronized void stop() {
        running = false;
        try { if (server != null) server.close(); } catch (Exception ignored) {}
        server = null;
    }

    public boolean isRunning() { return running; }

    public int port() {
        return server != null ? server.getLocalPort() : requestedPort;
    }

    private void acceptLoop() {
        while (running) {
            try {
                final Socket s = server.accept();
                Thread t = new Thread(new Runnable() {
                    public void run() { handle(s); }
                }, "mailnode-node-conn");
                t.setDaemon(true);
                t.start();
            } catch (IOException e) {
                if (running) {
                    try { Thread.sleep(200); } catch (InterruptedException ignored) {}
                }
            }
        }
    }

    private void handle(Socket s) {
        try {
            s.setSoTimeout(10000);
            InputStream in = new BufferedInputStream(s.getInputStream());
            String requestLine = readLine(in);
            if (requestLine == null) { s.close(); return; }
            String[] parts = requestLine.split("\\s+");
            String method = parts.length > 0 ? parts[0] : "";
            String path = parts.length > 1 ? parts[1] : "/";
            int contentLength = 0;
            String line;
            while ((line = readLine(in)) != null && line.length() > 0) {
                int colon = line.indexOf(':');
                if (colon > 0 && "content-length".equalsIgnoreCase(line.substring(0, colon).trim())) {
                    try { contentLength = Integer.parseInt(line.substring(colon + 1).trim()); }
                    catch (Exception ignored) {}
                }
            }
            byte[] body = new byte[0];
            if (contentLength > 0) {
                if (contentLength > 1024 * 1024) {
                    respond(s, 413, errorJson("消息过大"));
                    s.close();
                    return;
                }
                body = readExactly(in, contentLength);
            }
            String remote = s.getInetAddress() != null ? s.getInetAddress().getHostAddress() : "";
            if ("GET".equals(method) && "/health".equals(path)) {
                Map<String, Object> m = new LinkedHashMap<String, Object>();
                m.put("ok", true);
                m.put("app", "MailNode");
                m.put("version", MailNodeEngine.VERSION);
                respond(s, 200, Json.stringify(m));
            } else if ("GET".equals(method) && "/info".equals(path)) {
                respond(s, 200, Json.stringify(handler.info()));
            } else if ("POST".equals(method)
                    && ("/message".equals(path) || "/sync".equals(path))) {
                Map<String, Object> msg = Json.parseObject(new String(body, UTF8));
                String error = "/sync".equals(path)
                        ? handler.onSync(msg, remote)
                        : handler.onMessage(msg, remote);
                if (error == null) {
                    // Receipt carries the message id: the sender must verify
                    // it matches before counting direct delivery as success
                    // (defends against fake-success middleboxes/proxies).
                    Map<String, Object> m = new LinkedHashMap<String, Object>();
                    m.put("ok", true);
                    m.put("id", Json.str(msg, "id", ""));
                    m.put("app", "MailNode");
                    respond(s, 200, Json.stringify(m));
                } else {
                    respond(s, 403, errorJson(error));
                }
            } else {
                respond(s, 404, errorJson("not found"));
            }
        } catch (Exception ignored) {
        } finally {
            try { s.close(); } catch (Exception ignored) {}
        }
    }

    private static String errorJson(String msg) {
        Map<String, Object> m = new LinkedHashMap<String, Object>();
        m.put("ok", false);
        m.put("error", msg);
        return Json.stringify(m);
    }

    private void respond(Socket s, int code, String json) throws IOException {
        byte[] data = json.getBytes(UTF8);
        String head = "HTTP/1.1 " + code + (code == 200 ? " OK" : " Error") + "\r\n"
                + "Content-Type: application/json; charset=utf-8\r\n"
                + "Content-Length: " + data.length + "\r\n"
                + "Connection: close\r\n\r\n";
        OutputStream out = s.getOutputStream();
        out.write(head.getBytes(UTF8));
        out.write(data);
        out.flush();
    }

    private static String readLine(InputStream in) throws IOException {
        ByteArrayOutputStream bos = new ByteArrayOutputStream();
        int b;
        boolean any = false;
        while ((b = in.read()) >= 0) {
            any = true;
            if (b == '\n') break;
            if (b != '\r') bos.write(b);
            if (bos.size() > 16384) break;
        }
        if (!any && bos.size() == 0) return null;
        return new String(bos.toByteArray(), Charset.forName("ISO-8859-1"));
    }

    private static byte[] readExactly(InputStream in, int n) throws IOException {
        byte[] buf = new byte[n];
        int off = 0;
        while (off < n) {
            int r = in.read(buf, off, n - off);
            if (r < 0) break;
            off += r;
        }
        if (off < n) {
            byte[] trimmed = new byte[off];
            System.arraycopy(buf, 0, trimmed, 0, off);
            return trimmed;
        }
        return buf;
    }

    // ---- client side ----

    /** POST to a peer node; true only if HTTP 200 AND receipt id matches. */
    public static boolean postMessage(String host, int port, String json, int timeoutMs) {
        return postWithReceipt(host, port, "/message", json, timeoutMs);
    }

    public static boolean postSync(String host, int port, String json, int timeoutMs) {
        return postWithReceipt(host, port, "/sync", json, timeoutMs);
    }

    public static boolean postWithReceipt(String host, int port, String path,
                                          String json, int timeoutMs) {
        String expectedId = "";
        try {
            expectedId = Json.str(Json.parseObject(json), "id", "");
        } catch (Exception ignored) {}
        Socket s = new Socket();
        try {
            s.connect(new InetSocketAddress(host, port), timeoutMs);
            s.setSoTimeout(timeoutMs);
            byte[] data = json.getBytes(UTF8);
            String head = "POST " + path + " HTTP/1.1\r\n"
                    + "Host: " + host + ":" + port + "\r\n"
                    + "Content-Type: application/json; charset=utf-8\r\n"
                    + "Content-Length: " + data.length + "\r\n"
                    + "Connection: close\r\n\r\n";
            OutputStream out = s.getOutputStream();
            out.write(head.getBytes(UTF8));
            out.write(data);
            out.flush();
            InputStream in = new BufferedInputStream(s.getInputStream());
            String status = readLine(in);
            if (status == null || !status.contains(" 200")) return false;
            int len = -1;
            String line;
            while ((line = readLine(in)) != null && line.length() > 0) {
                int colon = line.indexOf(':');
                if (colon > 0 && "content-length".equalsIgnoreCase(
                        line.substring(0, colon).trim())) {
                    try { len = Integer.parseInt(line.substring(colon + 1).trim()); }
                    catch (Exception ignored) {}
                }
            }
            byte[] respBody = len > 0 ? readExactly(in, len) : readAll(in);
            Map<String, Object> receipt = Json.parseObject(new String(respBody, UTF8));
            // Old peers without a receipt id are NOT trusted as success.
            return Json.bool(receipt, "ok", false)
                    && expectedId.length() > 0
                    && expectedId.equals(Json.str(receipt, "id", ""));
        } catch (Exception e) {
            return false;
        } finally {
            try { s.close(); } catch (Exception ignored) {}
        }
    }

    /** Legacy raw POST (kept for tests/tools). */
    public static boolean postMessageRaw(String host, int port, String json, int timeoutMs) {
        Socket s = new Socket();
        try {
            s.connect(new InetSocketAddress(host, port), timeoutMs);
            s.setSoTimeout(timeoutMs);
            byte[] data = json.getBytes(UTF8);
            String head = "POST /message HTTP/1.1\r\n"
                    + "Host: " + host + ":" + port + "\r\n"
                    + "Content-Type: application/json; charset=utf-8\r\n"
                    + "Content-Length: " + data.length + "\r\n"
                    + "Connection: close\r\n\r\n";
            OutputStream out = s.getOutputStream();
            out.write(head.getBytes(UTF8));
            out.write(data);
            out.flush();
            String status = readLine(new BufferedInputStream(s.getInputStream()));
            return status != null && status.contains(" 200");
        } catch (Exception e) {
            return false;
        } finally {
            try { s.close(); } catch (Exception ignored) {}
        }
    }

    /** GET /info from a peer; null if unreachable. */
    public static Map<String, Object> fetchInfo(String host, int port, int timeoutMs) {
        Socket s = new Socket();
        try {
            s.connect(new InetSocketAddress(host, port), timeoutMs);
            s.setSoTimeout(timeoutMs);
            OutputStream out = s.getOutputStream();
            out.write(("GET /info HTTP/1.1\r\nHost: " + host + ":" + port
                    + "\r\nConnection: close\r\n\r\n").getBytes(UTF8));
            out.flush();
            InputStream in = new BufferedInputStream(s.getInputStream());
            String status = readLine(in);
            if (status == null || !status.contains(" 200")) return null;
            int len = -1;
            String line;
            while ((line = readLine(in)) != null && line.length() > 0) {
                int colon = line.indexOf(':');
                if (colon > 0 && "content-length".equalsIgnoreCase(line.substring(0, colon).trim())) {
                    try { len = Integer.parseInt(line.substring(colon + 1).trim()); }
                    catch (Exception ignored) {}
                }
            }
            byte[] body = len > 0 ? readExactly(in, len) : readAll(in);
            return Json.parseObject(new String(body, UTF8));
        } catch (Exception e) {
            return null;
        } finally {
            try { s.close(); } catch (Exception ignored) {}
        }
    }

    private static byte[] readAll(InputStream in) throws IOException {
        ByteArrayOutputStream bos = new ByteArrayOutputStream();
        byte[] buf = new byte[4096];
        int n;
        while ((n = in.read(buf)) > 0) bos.write(buf, 0, n);
        return bos.toByteArray();
    }
}
