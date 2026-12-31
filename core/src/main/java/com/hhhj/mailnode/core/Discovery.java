package com.hhhj.mailnode.core;

import java.net.DatagramPacket;
import java.net.DatagramSocket;
import java.net.InetAddress;
import java.net.NetworkInterface;
import java.nio.charset.Charset;
import java.util.ArrayList;
import java.util.Enumeration;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * LAN discovery over UDP broadcast (default port 39211). Each client
 * periodically announces {email, nickname, port, publicKey} and listens
 * for other MailNode nodes on the same network.
 */
public class Discovery {
    public interface Listener {
        void onPeerSeen(Models.Peer peer);
        Map<String, Object> announceInfo();
    }

    private static final Charset UTF8 = Charset.forName("UTF-8");
    private final int port;
    private final Listener listener;
    private volatile boolean running = false;
    private DatagramSocket socket;
    private Thread listenThread;
    private Thread announceThread;

    public Discovery(int port, Listener listener) {
        this.port = port;
        this.listener = listener;
    }

    public synchronized void start() {
        if (running) return;
        try {
            socket = new DatagramSocket(port);
            socket.setBroadcast(true);
            socket.setReuseAddress(true);
        } catch (Exception e) {
            // Discovery is best-effort; mail transport still works.
            socket = null;
            return;
        }
        running = true;
        listenThread = new Thread(new Runnable() {
            public void run() { listenLoop(); }
        }, "mailnode-discovery-listen");
        listenThread.setDaemon(true);
        listenThread.start();
        announceThread = new Thread(new Runnable() {
            public void run() { announceLoop(); }
        }, "mailnode-discovery-announce");
        announceThread.setDaemon(true);
        announceThread.start();
    }

    public synchronized void stop() {
        running = false;
        if (socket != null) socket.close();
        socket = null;
    }

    public boolean isRunning() { return running; }

    private void listenLoop() {
        byte[] buf = new byte[8192];
        while (running && socket != null) {
            try {
                DatagramPacket packet = new DatagramPacket(buf, buf.length);
                socket.receive(packet);
                String text = new String(packet.getData(), 0, packet.getLength(), UTF8);
                Map<String, Object> m = Json.parseObject(text);
                if (!"mailnode-announce".equals(Json.str(m, "type", ""))) continue;
                Models.Peer p = new Models.Peer();
                p.email = Json.str(m, "email", "").toLowerCase();
                p.nickname = Json.str(m, "nickname", "");
                p.host = packet.getAddress() != null
                        ? packet.getAddress().getHostAddress() : "";
                p.port = (int) Json.lng(m, "port", 39210);
                p.publicKey = Json.str(m, "publicKey", "");
                p.lastSeen = System.currentTimeMillis();
                if (p.email.length() > 0 && p.host.length() > 0) {
                    listener.onPeerSeen(p);
                }
            } catch (Exception e) {
                if (!running) break;
                try { Thread.sleep(300); } catch (InterruptedException ignored) {}
            }
        }
    }

    private void announceLoop() {
        while (running) {
            announceOnce();
            try { Thread.sleep(15000); } catch (InterruptedException ignored) {}
        }
    }

    public void announceOnce() {
        if (socket == null) return;
        try {
            Map<String, Object> info = listener.announceInfo();
            if (info == null) return;
            Map<String, Object> m = new LinkedHashMap<String, Object>(info);
            m.put("type", "mailnode-announce");
            byte[] data = Json.stringify(m).getBytes(UTF8);
            for (InetAddress target : broadcastAddresses()) {
                try {
                    socket.send(new DatagramPacket(data, data.length, target, port));
                } catch (Exception ignored) {
                }
            }
        } catch (Exception ignored) {
        }
    }

    static List<InetAddress> broadcastAddresses() {
        List<InetAddress> out = new ArrayList<InetAddress>();
        try {
            Enumeration<NetworkInterface> ifaces = NetworkInterface.getNetworkInterfaces();
            while (ifaces != null && ifaces.hasMoreElements()) {
                NetworkInterface ni = ifaces.nextElement();
                if (!ni.isUp() || ni.isLoopback()) continue;
                for (java.net.InterfaceAddress ia : ni.getInterfaceAddresses()) {
                    InetAddress b = ia.getBroadcast();
                    if (b != null) out.add(b);
                }
            }
        } catch (Exception ignored) {
        }
        try {
            out.add(InetAddress.getByName("255.255.255.255"));
        } catch (Exception ignored) {
        }
        return out;
    }

    /** Best-effort LAN IPv4 addresses of this device. */
    public static List<String> localAddresses() {
        List<String> out = new ArrayList<String>();
        try {
            Enumeration<NetworkInterface> ifaces = NetworkInterface.getNetworkInterfaces();
            while (ifaces != null && ifaces.hasMoreElements()) {
                NetworkInterface ni = ifaces.nextElement();
                if (!ni.isUp() || ni.isLoopback()) continue;
                Enumeration<InetAddress> addrs = ni.getInetAddresses();
                while (addrs.hasMoreElements()) {
                    InetAddress a = addrs.nextElement();
                    String host = a.getHostAddress();
                    if (host != null && host.indexOf(':') < 0) out.add(host);
                }
            }
        } catch (Exception ignored) {
        }
        return out;
    }
}
