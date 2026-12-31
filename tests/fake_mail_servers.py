#!/usr/bin/env python3
"""Fake local IMAP+SMTP servers for MailNode tests.

One shared mailbox: SMTP DATA appends a message, IMAP serves it back.
Usage: fake_mail_servers.py <smtp_port> <imap_port> <ready_file> [no-header-search]
Accepted credentials: any user, password must be "test-auth-code".
"""
import base64
import socket
import sys
import threading

PASSWORD = "test-auth-code"
MAILBOX = []          # INBOX list of bytes (raw RFC5322)
FOLDERS = {"INBOX": MAILBOX, "Junk": []}
LOCK = threading.Lock()
HEADER_SEARCH = True


def send(conn, line):
    conn.sendall((line + "\r\n").encode("utf-8"))


def readline(f):
    line = f.readline()
    if not line:
        return None
    return line.decode("utf-8", "replace").rstrip("\r\n")


def parse_quoted(s):
    out, cur, in_q, esc = [], "", False, False
    for ch in s:
        if esc:
            cur += ch
            esc = False
        elif ch == "\\" and in_q:
            esc = True
        elif ch == '"':
            if in_q:
                out.append(cur)
                cur = ""
            in_q = not in_q
        elif in_q:
            cur += ch
    return out


def handle_smtp(conn):
    f = conn.makefile("rb")
    send(conn, "220 fake.local ESMTP ready")
    authed = False
    mail_from = None
    while True:
        line = readline(f)
        if line is None:
            break
        up = line.upper()
        if up.startswith("EHLO") or up.startswith("HELO"):
            send(conn, "250-fake.local greets")
            send(conn, "250 AUTH LOGIN PLAIN")
        elif up == "STARTTLS":
            send(conn, "220 2.0.0 Ready to start TLS")
        elif up.startswith("AUTH LOGIN"):
            parts = line.split()
            if len(parts) >= 3:
                user_b64 = parts[2]
            else:
                send(conn, "334 " + base64.b64encode(b"Username:").decode())
                user_b64 = readline(f) or ""
            send(conn, "334 " + base64.b64encode(b"Password:").decode())
            pass_b64 = readline(f) or ""
            try:
                password = base64.b64decode(pass_b64).decode("utf-8", "replace")
            except Exception:
                password = ""
            if password == PASSWORD:
                authed = True
                send(conn, "235 2.7.0 Authentication successful")
            else:
                send(conn, "535 5.7.8 Authentication credentials invalid")
        elif up.startswith("AUTH PLAIN"):
            parts = line.split()
            token = parts[2] if len(parts) >= 3 else ""
            if not token:
                send(conn, "334 ")
                token = readline(f) or ""
            try:
                decoded = base64.b64decode(token).decode("utf-8", "replace")
                password = decoded.split("\x00")[-1]
            except Exception:
                password = ""
            if password == PASSWORD:
                authed = True
                send(conn, "235 2.7.0 Authentication successful")
            else:
                send(conn, "535 5.7.8 Authentication credentials invalid")
        elif up.startswith("MAIL FROM"):
            if not authed:
                send(conn, "530 5.7.0 Authentication required")
            else:
                mail_from = line
                send(conn, "250 2.1.0 Ok")
        elif up.startswith("RCPT TO"):
            send(conn, "250 2.1.5 Ok")
        elif up == "DATA":
            send(conn, "354 End data with <CR><LF>.<CR><LF>")
            chunks = []
            while True:
                raw = f.readline()
                if not raw or raw in (b".\r\n", b".\n"):
                    break
                if raw.startswith(b".."):
                    raw = raw[1:]
                chunks.append(raw)
            with LOCK:
                MAILBOX.append(b"".join(chunks))
            send(conn, "250 2.0.0 Ok: queued")
        elif up == "RSET":
            mail_from = None
            send(conn, "250 2.0.0 Ok")
        elif up == "QUIT":
            send(conn, "221 2.0.0 Bye")
            break
        elif up == "NOOP":
            send(conn, "250 2.0.0 Ok")
        else:
            send(conn, "502 5.5.2 Command not recognized")
    conn.close()


def handle_imap(conn):
    f = conn.makefile("rb")
    send(conn, "* OK fake IMAP ready")
    authed = False
    current_folder = "INBOX"
    while True:
        line = readline(f)
        if line is None:
            break
        parts = line.split(" ", 2)
        if len(parts) < 2:
            continue
        tag, cmd = parts[0], parts[1].upper()
        rest = parts[2] if len(parts) > 2 else ""
        if cmd == "LOGIN":
            # LOGIN "user" "pass"
            quoted = []
            cur, in_q, esc = "", False, False
            for ch in rest:
                if esc:
                    cur += ch
                    esc = False
                elif ch == "\\" and in_q:
                    esc = True
                elif ch == '"':
                    if in_q:
                        quoted.append(cur)
                        cur = ""
                    in_q = not in_q
                elif in_q:
                    cur += ch
            password = quoted[1] if len(quoted) >= 2 else ""
            if password == PASSWORD:
                authed = True
                send(conn, f"{tag} OK LOGIN completed")
            else:
                send(conn, f"{tag} NO [AUTHENTICATIONFAILED] Invalid credentials")
        elif cmd == "STARTTLS":
            send(conn, f"{tag} OK Begin TLS negotiation")
        elif cmd == "AUTHENTICATE":
            sub = rest.split()
            token = sub[1] if len(sub) >= 2 else ""
            if not token:
                send(conn, "+ ")
                token = readline(f) or ""
            try:
                decoded = base64.b64decode(token).decode("utf-8", "replace")
                password = decoded.rsplit("\x00", 1)[-1]
            except Exception:
                password = ""
            if password == PASSWORD:
                authed = True
                send(conn, f"{tag} OK AUTHENTICATE completed")
            else:
                send(conn, f"{tag} NO [AUTHENTICATIONFAILED] Invalid credentials")
        elif cmd == "LIST":
            with LOCK:
                names = list(FOLDERS.keys())
            for name in names:
                send(conn, f'* LIST (\\HasNoChildren) "/" "{name}"')
            send(conn, f"{tag} OK LIST completed")
        elif cmd == "CREATE":
            quoted = parse_quoted(rest)
            name = quoted[0] if quoted else rest.strip()
            with LOCK:
                FOLDERS.setdefault(name, [])
            send(conn, f"{tag} OK CREATE completed")
        elif cmd == "APPEND":
            quoted = parse_quoted(rest)
            name = quoted[0] if quoted else "INBOX"
            length = 0
            if "{" in rest and rest.endswith("}"):
                length = int(rest[rest.rindex("{") + 1:-1])
            send(conn, "+ Ready for literal data")
            data = b""
            while len(data) < length:
                chunk = f.read(length - len(data))
                if not chunk:
                    break
                data += chunk
            f.readline()
            with LOCK:
                if name not in FOLDERS:
                    send(conn, f"{tag} NO [TRYCREATE] No such folder")
                    continue
                FOLDERS[name].append(data)
            send(conn, f"{tag} OK APPEND completed")
        elif cmd == "ID":
            send(conn, '* ID ("name" "fake")')
            send(conn, f"{tag} OK ID completed")
        elif cmd == "CAPABILITY":
            send(conn, "* CAPABILITY IMAP4rev1 UIDPLUS")
            send(conn, f"{tag} OK CAPABILITY completed")
        elif cmd in ("SELECT", "EXAMINE"):
            quoted = parse_quoted(rest)
            name = quoted[0] if quoted else rest.strip()
            with LOCK:
                if name not in FOLDERS:
                    send(conn, f"{tag} NO [NONEXISTENT] No such folder")
                    continue
                current_folder = name
                n = len(FOLDERS[name])
            send(conn, "* FLAGS (\\Answered \\Flagged \\Deleted \\Seen \\Draft)")
            send(conn, f"* {n} EXISTS")
            send(conn, "* 0 RECENT")
            send(conn, f"* OK [UIDNEXT {n + 1}] Predicted next UID")
            send(conn, "* OK [UIDVALIDITY 1] UIDs valid")
            send(conn, f"{tag} OK [READ-WRITE] SELECT completed")
        elif cmd == "UID":
            sub = rest.split(" ", 1)
            subcmd = sub[0].upper()
            subrest = sub[1] if len(sub) > 1 else ""
            if subcmd == "SEARCH":
                if "HEADER" in subrest.upper() and not HEADER_SEARCH:
                    send(conn, f"{tag} BAD HEADER search not supported")
                    continue
                with LOCK:
                    msgs = list(FOLDERS[current_folder])
                uids = []
                for i, raw in enumerate(msgs):
                    if "HEADER" in subrest.upper():
                        if b"X-MailNode: 1" in raw:
                            uids.append(str(i + 1))
                    else:
                        uids.append(str(i + 1))
                send(conn, "* SEARCH" + (" " + " ".join(uids) if uids else ""))
                send(conn, f"{tag} OK SEARCH completed")
            elif subcmd == "FETCH":
                uid = int(subrest.split(" ")[0])
                with LOCK:
                    folder_msgs = FOLDERS[current_folder]
                    raw = folder_msgs[uid - 1] if 1 <= uid <= len(folder_msgs) else b""
                if "HEADER.FIELDS" in subrest.upper():
                    head = raw.split(b"\r\n\r\n", 1)[0]
                    kept = [ln for ln in head.split(b"\r\n")
                            if ln.upper().startswith((b"X-MAILNODE", b"SUBJECT:", b"FROM:"))]
                    head_bytes = b"\r\n".join(kept) + b"\r\n\r\n"
                    header = (f"* {uid} FETCH (UID {uid} BODY[HEADER.FIELDS "
                              f"(X-MAILNODE X-MAILNODE-SYNC SUBJECT FROM)] "
                              f"{{{len(head_bytes)}}}\r\n").encode()
                    conn.sendall(header + head_bytes + b")\r\n")
                else:
                    header = f"* {uid} FETCH (UID {uid} BODY[] {{{len(raw)}}}\r\n".encode()
                    conn.sendall(header + raw + b")\r\n")
                send(conn, f"{tag} OK FETCH completed")
            else:
                send(conn, f"{tag} BAD unknown UID command")
        elif cmd == "NOOP":
            send(conn, f"{tag} OK NOOP completed")
        elif cmd == "LOGOUT":
            send(conn, "* BYE logging out")
            send(conn, f"{tag} OK LOGOUT completed")
            break
        else:
            send(conn, f"{tag} BAD unknown command")
    conn.close()


def serve(port, handler):
    srv = socket.socket(socket.AF_INET, socket.SOCK_STREAM)
    srv.setsockopt(socket.SOL_SOCKET, socket.SO_REUSEADDR, 1)
    srv.bind(("127.0.0.1", port))
    srv.listen(16)
    while True:
        conn, _ = srv.accept()
        threading.Thread(target=handler, args=(conn,), daemon=True).start()


def main():
    global HEADER_SEARCH
    smtp_port, imap_port, ready_file = int(sys.argv[1]), int(sys.argv[2]), sys.argv[3]
    if len(sys.argv) > 4 and sys.argv[4] == "no-header-search":
        HEADER_SEARCH = False
    # Seed one ordinary (non-MailNode) email that must be ignored by the client.
    MAILBOX.append(
        b"From: News <news@example.com>\r\nTo: <bob@test.local>\r\n"
        b"Subject: daily news\r\nContent-Type: text/plain; charset=UTF-8\r\n\r\n"
        b"hello ordinary mail\r\n"
    )
    threading.Thread(target=serve, args=(smtp_port, handle_smtp), daemon=True).start()
    threading.Thread(target=serve, args=(imap_port, handle_imap), daemon=True).start()
    with open(ready_file, "w") as fh:
        fh.write("ready\n")
    threading.Event().wait()


if __name__ == "__main__":
    main()
