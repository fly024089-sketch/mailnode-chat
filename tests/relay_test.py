#!/usr/bin/env python3
"""Test the self-hosted relay (relay/MailNodeRelay.java) with a raw MQTT
client over real TCP: CONNECT, SUBSCRIBE, PUBLISH QoS1, retained, will.
Usage: relay_test.py <port>   (relay must already be running)
"""
import socket
import struct
import sys


def enc_len(n):
    out = b""
    while True:
        b = n % 128
        n //= 128
        if n:
            b |= 0x80
        out += bytes([b])
        if not n:
            return out


def pkt(header, payload):
    return bytes([header]) + enc_len(len(payload)) + payload


def utf(s):
    b = s.encode()
    return struct.pack(">H", len(b)) + b


def read_pkt(s):
    first = s.recv(1)
    if not first:
        raise EOFError("closed")
    mult, length = 1, 0
    while True:
        b = s.recv(1)[0]
        length += (b & 127) * mult
        mult *= 128
        if not b & 128:
            break
    data = b""
    while len(data) < length:
        chunk = s.recv(length - len(data))
        if not chunk:
            raise EOFError("closed mid-packet")
        data += chunk
    return first[0], data


def connect(port, client_id, will=None):
    s = socket.create_connection(("127.0.0.1", port), timeout=5)
    flags = 0x02
    payload = utf(client_id)
    if will:
        flags = 0x02 | 0x04 | (1 << 3) | 0x20
        payload += utf(will[0]) + struct.pack(">H", len(will[1])) + will[1]
    vh = utf("MQTT") + bytes([4, flags]) + struct.pack(">H", 30)
    s.sendall(pkt(0x10, vh + payload))
    header, body = read_pkt(s)
    assert header >> 4 == 2 and body[1] == 0, ("connack", header, body.hex())
    return s


def subscribe(s, topic, pid=1):
    s.sendall(pkt(0x82, struct.pack(">H", pid) + utf(topic) + bytes([1])))
    header, _ = read_pkt(s)
    assert header >> 4 == 9, ("suback", header)


def publish(s, topic, payload, pid=2, retain=False):
    header = 0x32 | (1 if retain else 0)
    s.sendall(pkt(header, utf(topic) + struct.pack(">H", pid) + payload))
    header, body = read_pkt(s)
    assert header >> 4 == 4, ("puback", header)


def expect_publish(s):
    header, body = read_pkt(s)
    assert header >> 4 == 3, ("publish", header)
    tlen = struct.unpack(">H", body[:2])[0]
    topic = body[2:2 + tlen].decode()
    qos = (header >> 1) & 3
    off = 2 + tlen
    if qos:
        pid = body[off:off + 2]
        off += 2
        s.sendall(pkt(0x40, pid))
    return topic, body[off:], bool(header & 1)


def main():
    port = int(sys.argv[1])
    sub = connect(port, "relay-test-sub")
    subscribe(sub, "mailnode/v1/inbox/testhash")
    pub = connect(port, "relay-test-pub")
    publish(pub, "mailnode/v1/inbox/testhash", b"hello-relay")
    topic, payload, retained = expect_publish(sub)
    assert payload == b"hello-relay" and not retained, (topic, payload)
    print("PASS relay publish/subscribe QoS1")

    publish(pub, "mailnode/v1/presence/testhash", b"online", pid=3, retain=True)
    late = connect(port, "relay-test-late")
    subscribe(late, "mailnode/v1/presence/testhash")
    topic, payload, retained = expect_publish(late)
    assert payload == b"online" and retained, (topic, payload, retained)
    print("PASS relay retained presence")

    will_client = connect(port, "relay-test-will",
                          will=("mailnode/v1/presence/testhash", b"offline"))
    will_client.close()  # ungraceful drop -> will fires
    topic, payload, retained = expect_publish(late)
    assert payload == b"offline", (topic, payload)
    print("PASS relay last will")

    for s in (sub, pub, late):
        try:
            s.sendall(pkt(0xE0, b""))
            s.close()
        except Exception:
            pass
    print("RELAY TESTS PASSED")


if __name__ == "__main__":
    main()
