import java.io.BufferedInputStream;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.ServerSocket;
import java.net.Socket;
import java.nio.charset.Charset;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CopyOnWriteArrayList;

/**
 * MailNode self-hosted relay: a minimal MQTT 3.1.1 broker subset
 * (CONNECT/CONNACK, SUBSCRIBE/SUBACK, PUBLISH QoS0/QoS1 + PUBACK,
 * retained messages, last will, PINGREQ/PINGRESP, DISCONNECT).
 *
 * Anyone can run this on their own server and point MailNode clients at
 * it (Settings -> 公网节点 -> 中继列表, add "your.host:1883:plain").
 * Chat payloads are end-to-end encrypted and signed by the clients, so
 * the relay operator cannot read messages.
 *
 * Build & run (JDK 8+):
 *   javac MailNodeRelay.java && java MailNodeRelay [port]   (default 1883)
 *
 * For TLS, terminate it in front (e.g. stunnel / nginx stream) and use
 * port 8883 with ":tls" in the client broker entry.
 */
public class MailNodeRelay {
    private static final Charset UTF8 = Charset.forName("UTF-8");

    static class Retained {
        byte[] payload;
        int qos;
    }

    static class Client {
        Socket socket;
        InputStream in;
        OutputStream out;
        String clientId = "";
        final List<String> subscriptions = new CopyOnWriteArrayList<String>();
        String willTopic;
        byte[] willPayload;
        boolean willRetain;
        volatile boolean alive = true;

        synchronized void send(int header, byte[] body) throws IOException {
            ByteArrayOutputStream packet = new ByteArrayOutputStream();
            packet.write(header);
            int len = body.length;
            do {
                int b = len % 128;
                len /= 128;
                if (len > 0) b |= 0x80;
                packet.write(b);
            } while (len > 0);
            packet.write(body);
            out.write(packet.toByteArray());
            out.flush();
        }
    }

    private final List<Client> clients = new CopyOnWriteArrayList<Client>();
    private final Map<String, Retained> retained =
            new ConcurrentHashMap<String, Retained>();
    // Offline QoS1 queue per clientId (persistent sessions).
    private final Map<String, List<Object[]>> offlineQueue =
            new ConcurrentHashMap<String, List<Object[]>>();
    private final Map<String, List<String>> persistentSubs =
            new ConcurrentHashMap<String, List<String>>();

    public static void main(String[] args) throws Exception {
        int port = args.length > 0 ? Integer.parseInt(args[0]) : 1883;
        new MailNodeRelay().serve(port);
    }

    void serve(int port) throws Exception {
        ServerSocket server = new ServerSocket(port);
        System.out.println("MailNodeRelay listening on port " + port);
        while (true) {
            final Socket socket = server.accept();
            Thread t = new Thread(new Runnable() {
                public void run() { handle(socket); }
            }, "relay-client");
            t.setDaemon(true);
            t.start();
        }
    }

    private void handle(Socket socket) {
        Client client = new Client();
        client.socket = socket;
        boolean graceful = false;
        try {
            client.in = new BufferedInputStream(socket.getInputStream());
            client.out = socket.getOutputStream();
            while (client.alive) {
                int[] header = readHeader(client.in);
                if (header == null) break;
                byte[] body = readFully(client.in, header[1]);
                int type = header[0] >> 4;
                if (type == 1) { // CONNECT
                    if (!handleConnect(client, body)) break;
                    clients.add(client);
                    System.out.println("connect " + client.clientId
                            + " from " + socket.getRemoteSocketAddress());
                } else if (type == 8) { // SUBSCRIBE
                    handleSubscribe(client, body);
                } else if (type == 3) { // PUBLISH
                    handlePublish(client, header[0], body);
                } else if (type == 12) { // PINGREQ
                    client.send(0xD0, new byte[0]);
                } else if (type == 14) { // DISCONNECT
                    graceful = true;
                    break;
                }
                // PUBACK etc.: nothing to do.
            }
        } catch (Exception e) {
            // drop
        } finally {
            client.alive = false;
            clients.remove(client);
            if (!graceful && client.willTopic != null) {
                publish(client.willTopic, client.willPayload, 1, client.willRetain, null);
            }
            try { socket.close(); } catch (Exception ignored) {}
            System.out.println("disconnect " + client.clientId);
        }
    }

    private boolean handleConnect(Client client, byte[] body) throws IOException {
        Cursor c = new Cursor(body);
        String protocol = c.utf();
        int level = c.u8();
        int flags = c.u8();
        c.u16(); // keepalive
        if (!"MQTT".equals(protocol) || level != 4) {
            client.send(0x20, new byte[]{0, 1});
            return false;
        }
        boolean cleanSession = (flags & 0x02) != 0;
        boolean will = (flags & 0x04) != 0;
        client.willRetain = (flags & 0x20) != 0;
        client.clientId = c.utf();
        if (client.clientId.length() == 0) {
            client.clientId = "relay-" + System.nanoTime();
        }
        if (will) {
            client.willTopic = c.utf();
            client.willPayload = c.binary();
        }
        boolean sessionPresent = false;
        if (!cleanSession) {
            List<String> subs = persistentSubs.get(client.clientId);
            if (subs != null && !subs.isEmpty()) {
                client.subscriptions.addAll(subs);
                sessionPresent = true;
            }
        } else {
            persistentSubs.remove(client.clientId);
            offlineQueue.remove(client.clientId);
        }
        client.send(0x20, new byte[]{(byte) (sessionPresent ? 1 : 0), 0});
        // Deliver queued offline messages.
        List<Object[]> queued = offlineQueue.remove(client.clientId);
        if (queued != null) {
            for (Object[] item : queued) {
                deliver(client, (String) item[0], (byte[]) item[1], 1, false);
            }
        }
        return true;
    }

    private void handleSubscribe(Client client, byte[] body) throws IOException {
        Cursor c = new Cursor(body);
        int packetId = c.u16();
        List<String> topics = new ArrayList<String>();
        List<Integer> granted = new ArrayList<Integer>();
        while (c.remaining() > 0) {
            String topic = c.utf();
            int qos = c.u8();
            topics.add(topic);
            granted.add(Math.min(qos, 1));
            if (!client.subscriptions.contains(topic)) {
                client.subscriptions.add(topic);
            }
        }
        persistentSubs.put(client.clientId,
                new ArrayList<String>(client.subscriptions));
        ByteArrayOutputStream ack = new ByteArrayOutputStream();
        ack.write((packetId >> 8) & 0xff);
        ack.write(packetId & 0xff);
        for (int g : granted) ack.write(g);
        client.send(0x90, ack.toByteArray());
        // Retained messages for the new subscriptions.
        for (String topic : topics) {
            for (Map.Entry<String, Retained> e : retained.entrySet()) {
                if (topicMatches(topic, e.getKey())) {
                    deliver(client, e.getKey(), e.getValue().payload, 1, true);
                }
            }
        }
    }

    private void handlePublish(Client from, int header, byte[] body) throws IOException {
        int qos = (header >> 1) & 0x03;
        boolean retain = (header & 0x01) != 0;
        Cursor c = new Cursor(body);
        String topic = c.utf();
        int packetId = qos > 0 ? c.u16() : 0;
        byte[] payload = c.rest();
        if (qos == 1) {
            from.send(0x40, new byte[]{
                    (byte) ((packetId >> 8) & 0xff), (byte) (packetId & 0xff)});
        }
        publish(topic, payload, qos, retain, from);
    }

    private void publish(String topic, byte[] payload, int qos,
                         boolean retain, Client from) {
        if (retain) {
            if (payload.length == 0) {
                retained.remove(topic);
            } else {
                Retained r = new Retained();
                r.payload = payload;
                r.qos = qos;
                retained.put(topic, r);
            }
        }
        for (Client client : clients) {
            if (!client.alive) continue;
            for (String sub : client.subscriptions) {
                if (topicMatches(sub, topic)) {
                    try {
                        deliver(client, topic, payload, Math.min(qos, 1), false);
                    } catch (Exception ignored) {}
                    break;
                }
            }
        }
        // Queue QoS1 for offline persistent sessions.
        if (qos == 1) {
            for (Map.Entry<String, List<String>> e : persistentSubs.entrySet()) {
                boolean online = false;
                for (Client client : clients) {
                    if (client.alive && client.clientId.equals(e.getKey())) {
                        online = true;
                        break;
                    }
                }
                if (online) continue;
                for (String sub : e.getValue()) {
                    if (topicMatches(sub, topic)) {
                        List<Object[]> queue = offlineQueue.get(e.getKey());
                        if (queue == null) {
                            queue = new CopyOnWriteArrayList<Object[]>();
                            offlineQueue.put(e.getKey(), queue);
                        }
                        if (queue.size() < 200) queue.add(new Object[]{topic, payload});
                        break;
                    }
                }
            }
        }
    }

    private int deliverSeq = 1;

    private synchronized void deliver(Client client, String topic, byte[] payload,
                                      int qos, boolean retainedFlag) throws IOException {
        ByteArrayOutputStream body = new ByteArrayOutputStream();
        writeUtf(body, topic);
        if (qos > 0) {
            int id = deliverSeq++;
            if (deliverSeq > 65535) deliverSeq = 1;
            body.write((id >> 8) & 0xff);
            body.write(id & 0xff);
        }
        body.write(payload);
        client.send(0x30 | (qos << 1) | (retainedFlag ? 1 : 0), body.toByteArray());
    }

    static boolean topicMatches(String filter, String topic) {
        if (filter.equals(topic)) return true;
        String[] f = filter.split("/");
        String[] t = topic.split("/");
        for (int i = 0; i < f.length; i++) {
            if ("#".equals(f[i])) return true;
            if (i >= t.length) return false;
            if (!"+".equals(f[i]) && !f[i].equals(t[i])) return false;
        }
        return f.length == t.length;
    }

    private static void writeUtf(ByteArrayOutputStream out, String s) throws IOException {
        byte[] b = s.getBytes(UTF8);
        out.write((b.length >> 8) & 0xff);
        out.write(b.length & 0xff);
        out.write(b);
    }

    private static int[] readHeader(InputStream in) throws IOException {
        int first = in.read();
        if (first < 0) return null;
        int multiplier = 1;
        int length = 0;
        int b;
        do {
            b = in.read();
            if (b < 0) return null;
            length += (b & 0x7f) * multiplier;
            multiplier *= 128;
        } while ((b & 0x80) != 0);
        return new int[]{first, length};
    }

    private static byte[] readFully(InputStream in, int n) throws IOException {
        byte[] buf = new byte[n];
        int off = 0;
        while (off < n) {
            int r = in.read(buf, off, n - off);
            if (r < 0) throw new IOException("closed");
            off += r;
        }
        return buf;
    }

    static class Cursor {
        private final byte[] data;
        private int pos;
        Cursor(byte[] data) { this.data = data; }
        int remaining() { return data.length - pos; }
        int u8() { return data[pos++] & 0xff; }
        int u16() {
            int v = ((data[pos] & 0xff) << 8) | (data[pos + 1] & 0xff);
            pos += 2;
            return v;
        }
        String utf() {
            int len = u16();
            String s = new String(data, pos, len, UTF8);
            pos += len;
            return s;
        }
        byte[] binary() {
            int len = u16();
            byte[] b = new byte[len];
            System.arraycopy(data, pos, b, 0, len);
            pos += len;
            return b;
        }
        byte[] rest() {
            byte[] b = new byte[data.length - pos];
            System.arraycopy(data, pos, b, 0, b.length);
            pos = data.length;
            return b;
        }
    }
}
