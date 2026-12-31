package com.hhhj.mailnode.core;

import java.net.DatagramPacket;
import java.net.DatagramSocket;
import java.net.InetAddress;
import java.security.SecureRandom;

/**
 * Minimal STUN client (RFC 5389 Binding) to learn the public UDP mapping
 * (reflexive address) for hole punching. Encode/parse are pure functions
 * so they can be tested without a network.
 */
public final class StunClient {
    private StunClient() {}

    public static class Mapped {
        public String host = "";
        public int port = 0;
        public String server = "";
        public long rttMs = 0;
        public String toString() { return host + ":" + port; }
    }

    private static final int MAGIC = 0x2112A442;

    public static byte[] encodeBindingRequest(byte[] transactionId12) {
        byte[] req = new byte[20];
        req[0] = 0x00; req[1] = 0x01; // Binding Request
        req[2] = 0x00; req[3] = 0x00; // length 0
        req[4] = (byte) (MAGIC >> 24); req[5] = (byte) (MAGIC >> 16);
        req[6] = (byte) (MAGIC >> 8); req[7] = (byte) MAGIC;
        System.arraycopy(transactionId12, 0, req, 8, 12);
        return req;
    }

    /** Parse a Binding Success response; null if not a valid mapped address. */
    public static Mapped parseBindingResponse(byte[] data, int length, byte[] transactionId12) {
        if (data == null || length < 20) return null;
        int type = ((data[0] & 0xff) << 8) | (data[1] & 0xff);
        if (type != 0x0101) return null; // Binding Success
        for (int i = 0; i < 12; i++) {
            if (data[8 + i] != transactionId12[i]) return null;
        }
        int off = 20;
        Mapped mapped = null;
        while (off + 4 <= length) {
            int attrType = ((data[off] & 0xff) << 8) | (data[off + 1] & 0xff);
            int attrLen = ((data[off + 2] & 0xff) << 8) | (data[off + 3] & 0xff);
            int valOff = off + 4;
            if (valOff + attrLen > length) break;
            if ((attrType == 0x0020 || attrType == 0x0001) && attrLen >= 8) {
                int family = data[valOff + 1] & 0xff;
                if (family == 0x01) { // IPv4
                    int port = ((data[valOff + 2] & 0xff) << 8) | (data[valOff + 3] & 0xff);
                    int ip = ((data[valOff + 4] & 0xff) << 24)
                            | ((data[valOff + 5] & 0xff) << 16)
                            | ((data[valOff + 6] & 0xff) << 8)
                            | (data[valOff + 7] & 0xff);
                    if (attrType == 0x0020) { // XOR-MAPPED-ADDRESS
                        port ^= (MAGIC >> 16);
                        ip ^= MAGIC;
                    }
                    Mapped m = new Mapped();
                    m.host = ((ip >> 24) & 0xff) + "." + ((ip >> 16) & 0xff)
                            + "." + ((ip >> 8) & 0xff) + "." + (ip & 0xff);
                    m.port = port;
                    if (attrType == 0x0020) return m; // prefer XOR form
                    mapped = m;
                }
            }
            off = valOff + ((attrLen + 3) / 4) * 4;
        }
        return mapped;
    }

    /** Query one STUN server from a specific local socket (so the mapping
     *  belongs to that socket — important for hole punching). */
    public static Mapped query(DatagramSocket socket, String server, int timeoutMs) {
        String host = server;
        int port = 3478;
        int colon = server.lastIndexOf(':');
        if (colon > 0) {
            host = server.substring(0, colon);
            try { port = Integer.parseInt(server.substring(colon + 1)); }
            catch (Exception ignored) {}
        }
        try {
            byte[] tid = new byte[12];
            new SecureRandom().nextBytes(tid);
            byte[] req = encodeBindingRequest(tid);
            InetAddress addr = InetAddress.getByName(host);
            long start = System.currentTimeMillis();
            int oldTimeout = socket.getSoTimeout();
            socket.setSoTimeout(timeoutMs);
            try {
                for (int attempt = 0; attempt < 2; attempt++) {
                    socket.send(new DatagramPacket(req, req.length, addr, port));
                    byte[] buf = new byte[2048];
                    DatagramPacket resp = new DatagramPacket(buf, buf.length);
                    try {
                        socket.receive(resp);
                    } catch (java.net.SocketTimeoutException e) {
                        continue;
                    }
                    Mapped m = parseBindingResponse(resp.getData(), resp.getLength(), tid);
                    if (m != null) {
                        m.server = server;
                        m.rttMs = System.currentTimeMillis() - start;
                        return m;
                    }
                }
            } finally {
                socket.setSoTimeout(oldTimeout);
            }
        } catch (Exception ignored) {
        }
        return null;
    }

    /** Try servers in order from a throwaway socket (diagnostics). */
    public static Mapped queryAny(java.util.List<String> servers, int timeoutMs) {
        DatagramSocket socket = null;
        try {
            socket = new DatagramSocket();
            for (String server : servers) {
                Mapped m = query(socket, server, timeoutMs);
                if (m != null) return m;
            }
        } catch (Exception ignored) {
        } finally {
            if (socket != null) socket.close();
        }
        return null;
    }
}
