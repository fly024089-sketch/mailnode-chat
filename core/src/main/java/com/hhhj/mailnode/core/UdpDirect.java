package com.hhhj.mailnode.core;

import java.net.DatagramPacket;
import java.net.DatagramSocket;
import java.net.InetAddress;
import java.nio.charset.Charset;
import java.util.HashMap;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;

/**
 * Reliable UDP direct channel for public-internet node-to-node delivery
 * (hole punching): both sides send probes to each other's STUN-mapped
 * candidate, then exchange chunked messages with per-chunk ACK +
 * retransmission. Payloads are the same signed/encrypted envelopes used
 * on the relay channel.
 *
 * Packet format (binary header + payload):
 *   magic "MN" | type(1) | msgIdHash(8) | seq(2) | total(2) | payload
 * Types: 1=probe, 2=data chunk, 3=ack (payload empty, seq=acked chunk)
 *
 * The datagram transport is injectable for tests (in-memory hub), the
 * production transport is a real DatagramSocket.
 */
public class UdpDirect {
    private static final Charset UTF8 = Charset.forName("UTF-8");
    static final int TYPE_PROBE = 1;
    static final int TYPE_DATA = 2;
    static final int TYPE_ACK = 3;
    private static final int CHUNK = 800;
    private static final int HEADER = 2 + 1 + 8 + 2 + 2;

    public interface Listener {
        /** A complete envelope JSON arrived from host:port. */
        void onEnvelope(String json, String host, int port);
        void onProbe(String host, int port);
    }

    public interface Transport {
        void send(byte[] data, String host, int port) throws Exception;
        /** Block up to timeoutMs; return packet or null. */
        Packet receive(int timeoutMs) throws Exception;
        int localPort();
        void close();
        /** Raw socket for STUN queries from the same mapping, or null. */
        java.net.DatagramSocket rawSocket();
    }

    public static class Packet {
        public byte[] data;
        public String host;
        public int port;
    }

    public static Transport socketTransport(final int port) throws Exception {
        final DatagramSocket socket = new DatagramSocket(port);
        socket.setReuseAddress(true);
        return new Transport() {
            public void send(byte[] data, String host, int p) throws Exception {
                socket.send(new DatagramPacket(data, data.length,
                        InetAddress.getByName(host), p));
            }
            public Packet receive(int timeoutMs) throws Exception {
                socket.setSoTimeout(timeoutMs);
                byte[] buf = new byte[65536];
                DatagramPacket dp = new DatagramPacket(buf, buf.length);
                try {
                    socket.receive(dp);
                } catch (java.net.SocketTimeoutException e) {
                    return null;
                }
                Packet packet = new Packet();
                packet.data = new byte[dp.getLength()];
                System.arraycopy(dp.getData(), 0, packet.data, 0, dp.getLength());
                packet.host = dp.getAddress() != null
                        ? dp.getAddress().getHostAddress() : "";
                packet.port = dp.getPort();
                return packet;
            }
            public int localPort() { return socket.getLocalPort(); }
            public void close() { socket.close(); }
            public DatagramSocket rawSocket() { return socket; }
        };
    }

    private final Transport transport;
    private final Listener listener;
    private volatile boolean running = false;
    private Thread thread;
    // Incoming assembly: msgKey -> chunks
    private final Map<String, byte[][]> assemblies =
            new ConcurrentHashMap<String, byte[][]>();
    private final Map<String, Long> assemblyTimes =
            new ConcurrentHashMap<String, Long>();
    // Outgoing ACK tracking: msgKey -> boolean[] acked
    private final Map<String, boolean[]> ackState =
            new ConcurrentHashMap<String, boolean[]>();

    public UdpDirect(Transport transport, Listener listener) {
        this.transport = transport;
        this.listener = listener;
    }

    public int localPort() { return transport.localPort(); }
    public java.net.DatagramSocket rawSocket() { return transport.rawSocket(); }
    public Transport transport() { return transport; }

    public synchronized void start() {
        if (running) return;
        running = true;
        thread = new Thread(new Runnable() {
            public void run() { loop(); }
        }, "mailnode-udp-direct");
        thread.setDaemon(true);
        thread.start();
    }

    public synchronized void stop() {
        running = false;
        transport.close();
    }

    public boolean isRunning() { return running; }

    private void loop() {
        while (running) {
            try {
                Packet packet = transport.receive(1000);
                if (packet == null) continue;
                handle(packet);
            } catch (Exception e) {
                if (!running) break;
                try { Thread.sleep(200); } catch (InterruptedException ignored) {}
            }
        }
    }

    private void handle(Packet packet) throws Exception {
        byte[] d = packet.data;
        if (d.length < HEADER || d[0] != 'M' || d[1] != 'N') return;
        int type = d[2] & 0xff;
        String msgKey = hex(d, 3, 8);
        int seq = ((d[11] & 0xff) << 8) | (d[12] & 0xff);
        int total = ((d[13] & 0xff) << 8) | (d[14] & 0xff);
        if (type == TYPE_PROBE) {
            // Reply with a probe so the peer's NAT mapping opens both ways.
            sendPacket(TYPE_PROBE, msgKey, 0, 0, new byte[0], packet.host, packet.port);
            if (listener != null) listener.onProbe(packet.host, packet.port);
            return;
        }
        if (type == TYPE_ACK) {
            boolean[] acked = ackState.get(msgKey);
            if (acked != null && seq >= 0 && seq < acked.length) {
                synchronized (acked) {
                    acked[seq] = true;
                    acked.notifyAll();
                }
            }
            return;
        }
        if (type == TYPE_DATA) {
            // ACK first (even duplicates), then assemble.
            sendPacket(TYPE_ACK, msgKey, seq, total, new byte[0], packet.host, packet.port);
            if (total <= 0 || total > 512 || seq < 0 || seq >= total) return;
            String key = packet.host + ":" + packet.port + "/" + msgKey;
            byte[][] chunks = assemblies.get(key);
            if (chunks == null || chunks.length != total) {
                chunks = new byte[total][];
                assemblies.put(key, chunks);
                assemblyTimes.put(key, System.currentTimeMillis());
            }
            byte[] payload = new byte[d.length - HEADER];
            System.arraycopy(d, HEADER, payload, 0, payload.length);
            chunks[seq] = payload;
            boolean complete = true;
            int size = 0;
            for (byte[] c : chunks) {
                if (c == null) { complete = false; break; }
                size += c.length;
            }
            if (complete) {
                assemblies.remove(key);
                assemblyTimes.remove(key);
                byte[] all = new byte[size];
                int off = 0;
                for (byte[] c : chunks) {
                    System.arraycopy(c, 0, all, off, c.length);
                    off += c.length;
                }
                if (listener != null) {
                    listener.onEnvelope(new String(all, UTF8), packet.host, packet.port);
                }
            }
            pruneAssemblies();
        }
    }

    private void pruneAssemblies() {
        long now = System.currentTimeMillis();
        for (Map.Entry<String, Long> e : assemblyTimes.entrySet()) {
            if (now - e.getValue() > 60000) {
                assemblies.remove(e.getKey());
                assemblyTimes.remove(e.getKey());
            }
        }
    }

    /** Send hole-punch probes to a candidate (opens our NAT mapping). */
    public void probe(String host, int port) {
        try {
            for (int i = 0; i < 3; i++) {
                sendPacket(TYPE_PROBE, "0000000000000000", 0, 0, new byte[0], host, port);
            }
        } catch (Exception ignored) {
        }
    }

    /**
     * Reliably send an envelope JSON to host:port. Probes first, then
     * chunks with ACK/retransmit. True only when every chunk was ACKed.
     */
    public boolean sendReliable(String json, String host, int port, long timeoutMs) {
        byte[] data = json.getBytes(UTF8);
        int total = Math.max(1, (data.length + CHUNK - 1) / CHUNK);
        String msgKey = CryptoBox.sha256Hex(json).substring(0, 16);
        boolean[] acked = new boolean[total];
        ackState.put(msgKey, acked);
        try {
            probe(host, port);
            long deadline = System.currentTimeMillis() + timeoutMs;
            while (System.currentTimeMillis() < deadline) {
                boolean allAcked = true;
                for (int seq = 0; seq < total; seq++) {
                    synchronized (acked) {
                        if (acked[seq]) continue;
                    }
                    allAcked = false;
                    int off = seq * CHUNK;
                    int len = Math.min(CHUNK, data.length - off);
                    byte[] chunk = new byte[len];
                    System.arraycopy(data, off, chunk, 0, len);
                    sendPacket(TYPE_DATA, msgKey, seq, total, chunk, host, port);
                }
                if (allAcked) return true;
                synchronized (acked) {
                    acked.wait(350);
                }
            }
            synchronized (acked) {
                for (boolean b : acked) if (!b) return false;
            }
            return true;
        } catch (Exception e) {
            return false;
        } finally {
            ackState.remove(msgKey);
        }
    }

    private void sendPacket(int type, String msgKey, int seq, int total,
                            byte[] payload, String host, int port) throws Exception {
        byte[] packet = new byte[HEADER + payload.length];
        packet[0] = 'M';
        packet[1] = 'N';
        packet[2] = (byte) type;
        byte[] keyBytes = unhex(msgKey);
        System.arraycopy(keyBytes, 0, packet, 3, 8);
        packet[11] = (byte) ((seq >> 8) & 0xff);
        packet[12] = (byte) (seq & 0xff);
        packet[13] = (byte) ((total >> 8) & 0xff);
        packet[14] = (byte) (total & 0xff);
        System.arraycopy(payload, 0, packet, HEADER, payload.length);
        transport.send(packet, host, port);
    }

    private static String hex(byte[] data, int off, int len) {
        StringBuilder sb = new StringBuilder();
        for (int i = 0; i < len; i++) sb.append(String.format("%02x", data[off + i] & 0xff));
        return sb.toString();
    }

    private static byte[] unhex(String s) {
        byte[] out = new byte[s.length() / 2];
        for (int i = 0; i < out.length; i++) {
            out[i] = (byte) Integer.parseInt(s.substring(i * 2, i * 2 + 2), 16);
        }
        return out;
    }

    /** In-memory hub transport for tests: endpoints addressed by port. */
    public static class Hub {
        private final Map<Integer, java.util.concurrent.BlockingQueue<Packet>> queues =
                new HashMap<Integer, java.util.concurrent.BlockingQueue<Packet>>();

        public synchronized Transport endpoint(final int port) {
            final java.util.concurrent.BlockingQueue<Packet> queue =
                    new java.util.concurrent.LinkedBlockingQueue<Packet>();
            queues.put(port, queue);
            return new Transport() {
                public void send(byte[] data, String host, int p) {
                    java.util.concurrent.BlockingQueue<Packet> target;
                    synchronized (Hub.this) { target = queues.get(p); }
                    if (target == null) return;
                    Packet packet = new Packet();
                    packet.data = data;
                    packet.host = "127.0.0.1";
                    packet.port = port;
                    target.offer(packet);
                }
                public Packet receive(int timeoutMs) throws Exception {
                    return queue.poll(timeoutMs,
                            java.util.concurrent.TimeUnit.MILLISECONDS);
                }
                public int localPort() { return port; }
                public void close() {}
                public java.net.DatagramSocket rawSocket() { return null; }
            };
        }
    }
}
