import com.hhhj.mailnode.core.MqttClient;

import java.io.BufferedInputStream;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.io.PipedInputStream;
import java.io.PipedOutputStream;
import java.nio.charset.Charset;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CopyOnWriteArrayList;

/**
 * In-memory fake MQTT broker (same subset as relay/MailNodeRelay) over
 * piped streams, so the production MqttClient wire protocol is tested
 * without a network. Records published payloads for assertions.
 */
public class FakeMqttBroker implements MqttClient.TransportFactory {
    private static final Charset UTF8 = Charset.forName("UTF-8");

    static class Client {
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
    private final Map<String, byte[]> retained = new ConcurrentHashMap<String, byte[]>();
    public final List<String> publishedTopics = new CopyOnWriteArrayList<String>();
    public final List<byte[]> publishedPayloads = new CopyOnWriteArrayList<byte[]>();

    public MqttClient.Streams connect(String host, int port, boolean tls, int timeoutMs)
            throws IOException {
        PipedInputStream clientIn = new PipedInputStream(65536);
        PipedOutputStream serverOut = new PipedOutputStream(clientIn);
        PipedInputStream serverIn = new PipedInputStream(65536);
        PipedOutputStream clientOut = new PipedOutputStream(serverIn);
        final Client client = new Client();
        client.in = new BufferedInputStream(serverIn);
        client.out = serverOut;
        Thread t = new Thread(new Runnable() {
            public void run() { handle(client); }
        }, "fake-mqtt-broker");
        t.setDaemon(true);
        t.start();
        return new MqttClient.Streams(clientIn, clientOut);
    }

    private void handle(Client client) {
        boolean graceful = false;
        try {
            while (client.alive) {
                int[] header = readHeader(client.in);
                if (header == null) break;
                byte[] body = readFully(client.in, header[1]);
                int type = header[0] >> 4;
                if (type == 1) { // CONNECT
                    Cursor c = new Cursor(body);
                    c.utf(); c.u8();
                    int flags = c.u8();
                    c.u16();
                    client.clientId = c.utf();
                    if ((flags & 0x04) != 0) {
                        client.willTopic = c.utf();
                        client.willPayload = c.binary();
                        client.willRetain = (flags & 0x20) != 0;
                    }
                    clients.add(client);
                    client.send(0x20, new byte[]{0, 0});
                } else if (type == 8) { // SUBSCRIBE
                    Cursor c = new Cursor(body);
                    int packetId = c.u16();
                    List<String> topics = new ArrayList<String>();
                    ByteArrayOutputStream ack = new ByteArrayOutputStream();
                    ack.write((packetId >> 8) & 0xff);
                    ack.write(packetId & 0xff);
                    while (c.remaining() > 0) {
                        String topic = c.utf();
                        int qos = c.u8();
                        topics.add(topic);
                        ack.write(Math.min(qos, 1));
                        if (!client.subscriptions.contains(topic)) {
                            client.subscriptions.add(topic);
                        }
                    }
                    client.send(0x90, ack.toByteArray());
                    for (String topic : topics) {
                        for (Map.Entry<String, byte[]> e : retained.entrySet()) {
                            if (topicMatches(topic, e.getKey())) {
                                deliver(client, e.getKey(), e.getValue(), true);
                            }
                        }
                    }
                } else if (type == 3) { // PUBLISH
                    int qos = (header[0] >> 1) & 0x03;
                    boolean retain = (header[0] & 0x01) != 0;
                    Cursor c = new Cursor(body);
                    String topic = c.utf();
                    int packetId = qos > 0 ? c.u16() : 0;
                    byte[] payload = c.rest();
                    publishedTopics.add(topic);
                    publishedPayloads.add(payload);
                    if (qos == 1) {
                        client.send(0x40, new byte[]{
                                (byte) ((packetId >> 8) & 0xff),
                                (byte) (packetId & 0xff)});
                    }
                    publish(topic, payload, retain);
                } else if (type == 12) { // PINGREQ
                    client.send(0xD0, new byte[0]);
                } else if (type == 14) { // DISCONNECT
                    graceful = true;
                    break;
                }
            }
        } catch (Exception ignored) {
        } finally {
            client.alive = false;
            clients.remove(client);
            if (!graceful && client.willTopic != null) {
                publish(client.willTopic, client.willPayload, client.willRetain);
            }
        }
    }

    private void publish(String topic, byte[] payload, boolean retain) {
        if (retain) {
            if (payload.length == 0) retained.remove(topic);
            else retained.put(topic, payload);
        }
        for (Client client : clients) {
            if (!client.alive) continue;
            for (String sub : client.subscriptions) {
                if (topicMatches(sub, topic)) {
                    try { deliver(client, topic, payload, false); }
                    catch (Exception ignored) {}
                    break;
                }
            }
        }
    }

    private int deliverSeq = 1;

    private synchronized void deliver(Client client, String topic, byte[] payload,
                                      boolean retainedFlag) throws IOException {
        ByteArrayOutputStream body = new ByteArrayOutputStream();
        byte[] topicBytes = topic.getBytes(UTF8);
        body.write((topicBytes.length >> 8) & 0xff);
        body.write(topicBytes.length & 0xff);
        body.write(topicBytes);
        int id = deliverSeq++;
        body.write((id >> 8) & 0xff);
        body.write(id & 0xff);
        body.write(payload);
        client.send(0x32 | (retainedFlag ? 1 : 0), body.toByteArray());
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
