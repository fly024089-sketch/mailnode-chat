package com.hhhj.mailnode.core;

import java.io.BufferedInputStream;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.InetSocketAddress;
import java.net.Socket;
import java.nio.charset.Charset;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicInteger;
import javax.net.ssl.SSLSocket;
import javax.net.ssl.SSLSocketFactory;

/**
 * Minimal MQTT 3.1.1 client, zero dependencies: CONNECT (with last will),
 * PUBLISH QoS0/QoS1 (+PUBACK), SUBSCRIBE, PINGREQ heartbeat, DISCONNECT.
 * TLS (8883) or plain (1883). The transport is injectable so tests can run
 * the exact wire protocol over in-memory pipes against a fake broker.
 *
 * The relay/broker is a replaceable pipe, not a MailNode server: chat
 * payloads are end-to-end encrypted and signed before they reach it.
 */
public class MqttClient {
    private static final Charset UTF8 = Charset.forName("UTF-8");

    public interface Listener {
        void onMessage(String topic, byte[] payload, boolean retained);
        void onDisconnected(String reason);
    }

    /** Creates a connected byte stream to a broker. */
    public interface TransportFactory {
        Streams connect(String host, int port, boolean tls, int timeoutMs) throws IOException;
    }

    public static class Streams {
        public InputStream in;
        public OutputStream out;
        public Socket socket;
        public Streams(InputStream in, OutputStream out) {
            this.in = new BufferedInputStream(in);
            this.out = out;
        }
        void close() {
            try { if (socket != null) socket.close(); } catch (Exception ignored) {}
            try { if (in != null) in.close(); } catch (Exception ignored) {}
            try { if (out != null) out.close(); } catch (Exception ignored) {}
        }
    }

    public static final TransportFactory SOCKET_FACTORY = new TransportFactory() {
        public Streams connect(String host, int port, boolean tls, int timeoutMs)
                throws IOException {
            Socket socket;
            if (tls) {
                SSLSocketFactory f = (SSLSocketFactory) SSLSocketFactory.getDefault();
                SSLSocket s = (SSLSocket) f.createSocket();
                s.connect(new InetSocketAddress(host, port), timeoutMs);
                s.setSoTimeout(0);
                try {
                    javax.net.ssl.SSLParameters params = s.getSSLParameters();
                    params.setEndpointIdentificationAlgorithm("HTTPS");
                    params.setServerNames(java.util.Collections.singletonList(
                            new javax.net.ssl.SNIHostName(host)));
                    s.setSSLParameters(params);
                } catch (Exception ignored) {}
                s.startHandshake();
                socket = s;
            } else {
                socket = new Socket();
                socket.connect(new InetSocketAddress(host, port), timeoutMs);
            }
            socket.setTcpNoDelay(true);
            Streams st = new Streams(socket.getInputStream(), socket.getOutputStream());
            st.socket = socket;
            return st;
        }
    };

    private final String clientId;
    private final Listener listener;
    private final TransportFactory factory;
    private Streams streams;
    private volatile boolean connected = false;
    private volatile boolean closed = false;
    private final AtomicInteger packetIdSeq = new AtomicInteger(1);
    private final Map<Integer, Object> pubAckWaiters =
            new ConcurrentHashMap<Integer, Object>();
    private final Map<Integer, Boolean> pubAckResults =
            new ConcurrentHashMap<Integer, Boolean>();
    private String brokerLabel = "";
    private Thread readerThread;
    private Thread pingThread;
    private volatile long lastWriteAt = 0;

    public MqttClient(String clientId, Listener listener) {
        this(clientId, listener, null);
    }

    public MqttClient(String clientId, Listener listener, TransportFactory factory) {
        this.clientId = clientId;
        this.listener = listener;
        this.factory = factory == null ? SOCKET_FACTORY : factory;
    }

    public boolean isConnected() { return connected; }
    public String brokerLabel() { return brokerLabel; }

    /**
     * Connect to host:port. willTopic/willPayload (retained) are published
     * by the broker if we drop ungracefully — used for offline presence.
     */
    public synchronized void connect(String host, int port, boolean tls,
                                     String willTopic, byte[] willPayload,
                                     int timeoutMs) throws IOException {
        closeQuietly();
        closed = false;
        streams = factory.connect(host, port, tls, timeoutMs);
        brokerLabel = host + ":" + port + (tls ? " (TLS)" : "");
        try {
            ByteArrayOutputStream vh = new ByteArrayOutputStream();
            writeUtf(vh, "MQTT");
            vh.write(4); // protocol level 3.1.1
            int flags = 0x02; // clean session = false? bit1: clean session.
            // We want a persistent session so QoS1 inbox mail queues while
            // offline: cleanSession=false.
            flags = 0x00;
            if (willTopic != null && willTopic.length() > 0) {
                flags |= 0x04 | (1 << 3) | 0x20; // will, QoS1, retained
            }
            vh.write(flags);
            vh.write(0); vh.write(60); // keepalive 60s
            ByteArrayOutputStream payload = new ByteArrayOutputStream();
            writeUtf(payload, clientId);
            if (willTopic != null && willTopic.length() > 0) {
                writeUtf(payload, willTopic);
                writeBinary(payload, willPayload == null ? new byte[0] : willPayload);
            }
            writePacket(0x10, concat(vh.toByteArray(), payload.toByteArray()));
            // CONNACK
            int[] header = readPacketHeader();
            byte[] body = readFully(header[1]);
            if ((header[0] >> 4) != 2 || body.length < 2) {
                throw new IOException("MQTT 连接被拒绝（非 CONNACK 响应）");
            }
            if (body[1] != 0) {
                throw new IOException("MQTT 连接被拒绝，返回码 " + (body[1] & 0xff));
            }
            connected = true;
            startReader();
            startPing();
        } catch (IOException e) {
            closeQuietly();
            throw e;
        }
    }

    public synchronized boolean publish(String topic, byte[] payload, int qos,
                                        boolean retained, long waitMs) {
        if (!connected) return false;
        try {
            int packetId = 0;
            ByteArrayOutputStream body = new ByteArrayOutputStream();
            writeUtf(body, topic);
            if (qos > 0) {
                packetId = nextPacketId();
                body.write((packetId >> 8) & 0xff);
                body.write(packetId & 0xff);
            }
            body.write(payload);
            int header = 0x30 | (qos << 1) | (retained ? 1 : 0);
            Object waiter = new Object();
            if (qos > 0) pubAckWaiters.put(packetId, waiter);
            writePacket(header, body.toByteArray());
            if (qos == 0) return true;
            long deadline = System.currentTimeMillis() + waitMs;
            synchronized (waiter) {
                while (!pubAckResults.containsKey(packetId) && connected) {
                    long remain = deadline - System.currentTimeMillis();
                    if (remain <= 0) break;
                    waiter.wait(remain);
                }
            }
            pubAckWaiters.remove(packetId);
            Boolean ok = pubAckResults.remove(packetId);
            return ok != null && ok.booleanValue();
        } catch (Exception e) {
            return false;
        }
    }

    public synchronized boolean subscribe(String topic, int qos) {
        if (!connected) return false;
        try {
            int packetId = nextPacketId();
            ByteArrayOutputStream body = new ByteArrayOutputStream();
            body.write((packetId >> 8) & 0xff);
            body.write(packetId & 0xff);
            writeUtf(body, topic);
            body.write(qos);
            writePacket(0x82, body.toByteArray());
            return true;
        } catch (Exception e) {
            return false;
        }
    }

    public void disconnect() {
        closed = true;
        try {
            if (connected) writePacket(0xE0, new byte[0]);
        } catch (Exception ignored) {}
        closeQuietly();
    }

    private synchronized void closeQuietly() {
        connected = false;
        if (streams != null) streams.close();
        streams = null;
        for (Object waiter : pubAckWaiters.values()) {
            synchronized (waiter) { waiter.notifyAll(); }
        }
    }

    private int nextPacketId() {
        int id = packetIdSeq.incrementAndGet();
        if (id > 65535) {
            packetIdSeq.set(1);
            id = 1;
        }
        return id;
    }

    private void startReader() {
        readerThread = new Thread(new Runnable() {
            public void run() { readerLoop(); }
        }, "mailnode-mqtt-reader");
        readerThread.setDaemon(true);
        readerThread.start();
    }

    private void startPing() {
        pingThread = new Thread(new Runnable() {
            public void run() {
                while (connected && !closed) {
                    try { Thread.sleep(20000); } catch (InterruptedException e) { break; }
                    if (!connected || closed) break;
                    if (System.currentTimeMillis() - lastWriteAt > 30000) {
                        try {
                            synchronized (MqttClient.this) {
                                writePacket(0xC0, new byte[0]);
                            }
                        } catch (Exception e) {
                            onDrop("心跳失败: " + e.getMessage());
                            break;
                        }
                    }
                }
            }
        }, "mailnode-mqtt-ping");
        pingThread.setDaemon(true);
        pingThread.start();
    }

    private void readerLoop() {
        try {
            while (connected && !closed) {
                int[] header = readPacketHeader();
                byte[] body = readFully(header[1]);
                int type = header[0] >> 4;
                if (type == 3) { // PUBLISH
                    int qos = (header[0] >> 1) & 0x03;
                    boolean retained = (header[0] & 0x01) != 0;
                    int topicLen = ((body[0] & 0xff) << 8) | (body[1] & 0xff);
                    String topic = new String(body, 2, topicLen, UTF8);
                    int off = 2 + topicLen;
                    int packetId = 0;
                    if (qos > 0) {
                        packetId = ((body[off] & 0xff) << 8) | (body[off + 1] & 0xff);
                        off += 2;
                    }
                    byte[] payload = new byte[body.length - off];
                    System.arraycopy(body, off, payload, 0, payload.length);
                    if (qos == 1) {
                        synchronized (this) {
                            writePacket(0x40, new byte[]{
                                    (byte) ((packetId >> 8) & 0xff),
                                    (byte) (packetId & 0xff)});
                        }
                    }
                    if (listener != null) listener.onMessage(topic, payload, retained);
                } else if (type == 4) { // PUBACK
                    int packetId = ((body[0] & 0xff) << 8) | (body[1] & 0xff);
                    pubAckResults.put(packetId, Boolean.TRUE);
                    Object waiter = pubAckWaiters.get(packetId);
                    if (waiter != null) {
                        synchronized (waiter) { waiter.notifyAll(); }
                    }
                }
                // SUBACK (9), PINGRESP (13): nothing to do.
            }
        } catch (Exception e) {
            if (!closed) onDrop(String.valueOf(e.getMessage()));
        }
    }

    private void onDrop(String reason) {
        boolean was = connected;
        closeQuietly();
        if (was && listener != null) listener.onDisconnected(reason);
    }

    // ---- wire helpers ----

    private void writePacket(int header, byte[] body) throws IOException {
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        out.write(header);
        int len = body.length;
        do {
            int b = len % 128;
            len /= 128;
            if (len > 0) b |= 0x80;
            out.write(b);
        } while (len > 0);
        out.write(body);
        streams.out.write(out.toByteArray());
        streams.out.flush();
        lastWriteAt = System.currentTimeMillis();
    }

    private int[] readPacketHeader() throws IOException {
        int first = streams.in.read();
        if (first < 0) throw new IOException("MQTT 连接关闭");
        int multiplier = 1;
        int length = 0;
        int b;
        do {
            b = streams.in.read();
            if (b < 0) throw new IOException("MQTT 连接关闭");
            length += (b & 0x7f) * multiplier;
            multiplier *= 128;
        } while ((b & 0x80) != 0);
        return new int[]{first, length};
    }

    private byte[] readFully(int n) throws IOException {
        byte[] buf = new byte[n];
        int off = 0;
        while (off < n) {
            int r = streams.in.read(buf, off, n - off);
            if (r < 0) throw new IOException("MQTT 连接关闭");
            off += r;
        }
        return buf;
    }

    private static void writeUtf(ByteArrayOutputStream out, String s) throws IOException {
        byte[] b = s.getBytes(UTF8);
        out.write((b.length >> 8) & 0xff);
        out.write(b.length & 0xff);
        out.write(b);
    }

    private static void writeBinary(ByteArrayOutputStream out, byte[] b) throws IOException {
        out.write((b.length >> 8) & 0xff);
        out.write(b.length & 0xff);
        out.write(b);
    }

    private static byte[] concat(byte[] a, byte[] b) {
        byte[] out = new byte[a.length + b.length];
        System.arraycopy(a, 0, out, 0, a.length);
        System.arraycopy(b, 0, out, a.length, b.length);
        return out;
    }
}
