#!/usr/bin/env python3
"""Tiny HTTP client for node-server tests (real TCP, inbound to the Java server).

Usage:
  http_client.py post <port> <json-file>   -> prints HTTP status code
  http_client.py get  <port> <path>        -> prints response body
"""
import socket
import sys


def request(port, raw):
    s = socket.create_connection(("127.0.0.1", port), timeout=5)
    s.sendall(raw)
    chunks = []
    while True:
        data = s.recv(8192)
        if not data:
            break
        chunks.append(data)
    s.close()
    return b"".join(chunks)


def main():
    mode, port = sys.argv[1], int(sys.argv[2])
    if mode == "post":
        with open(sys.argv[3], "rb") as fh:
            body = fh.read()
        raw = (b"POST /message HTTP/1.1\r\nHost: 127.0.0.1\r\n"
               b"Content-Type: application/json; charset=utf-8\r\n"
               b"Content-Length: " + str(len(body)).encode() + b"\r\n"
               b"Connection: close\r\n\r\n" + body)
        resp = request(port, raw)
        status = resp.split(b" ", 2)[1].decode() if b" " in resp else "0"
        print(status)
    else:
        path = sys.argv[3]
        raw = ("GET " + path + " HTTP/1.1\r\nHost: 127.0.0.1\r\n"
               "Connection: close\r\n\r\n").encode()
        resp = request(port, raw)
        body = resp.split(b"\r\n\r\n", 1)[1] if b"\r\n\r\n" in resp else b""
        sys.stdout.write(body.decode("utf-8", "replace"))


if __name__ == "__main__":
    main()
