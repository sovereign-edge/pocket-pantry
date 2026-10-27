#!/usr/bin/env python3
"""
Relay that lets claude.ai reach the Pocket Pantry connector on a phone.

claude.ai's custom connectors can only call a public HTTPS URL, and can't send a fixed Authorization header. Tailscale
Funnel gives this Mac a public URL; this relay sits behind it and:
  - accepts only requests whose path starts with a long random secret (anything else gets 404),
  - rewrites the path to /mcp, sets the Host header to the phone's address (the phone's server checks it), and adds
    the connector's bearer token, read from Claude Code's config (~/.claude.json) so it is stored in one place only,
  - forwards the connection to the phone over Tailscale and relays bytes both ways (SSE streams included).

Config: ~/.config/pocket-pantry-funnel.json  {"secret": "...", "phone": "100.x.y.z:47634", "listen": 47640}
"""
import json, os, re, secrets, socket, sys, threading, time


def log(msg):
    print(time.strftime("%Y-%m-%d %H:%M:%S"), msg, flush=True)

CONFIG = os.path.expanduser("~/.config/pocket-pantry-funnel.json")
CLAUDE_JSON = os.path.expanduser("~/.claude.json")


def load_config():
    cfg = {}
    if os.path.exists(CONFIG):
        with open(CONFIG) as f:
            cfg = json.load(f)
    changed = False
    if not cfg.get("secret"):
        cfg["secret"] = secrets.token_urlsafe(24)
        changed = True
    cfg.setdefault("phone", "100.x.y.z:47634")
    cfg.setdefault("listen", 47640)
    if changed:
        os.makedirs(os.path.dirname(CONFIG), exist_ok=True)
        with open(CONFIG, "w") as f:
            json.dump(cfg, f, indent=2)
        os.chmod(CONFIG, 0o600)
    return cfg


def bearer_token():
    with open(CLAUDE_JSON) as f:
        d = json.load(f)
    auth = (d.get("mcpServers", {}).get("pocket-pantry", {}).get("headers", {}) or {}).get("Authorization", "")
    if not auth.startswith("Bearer "):
        raise SystemExit("pocket-pantry is not registered in Claude Code (no Authorization header in ~/.claude.json)")
    return auth


def read_head(sock):
    buf = b""
    while b"\r\n\r\n" not in buf:
        chunk = sock.recv(65536)
        if not chunk:
            return None, b""
        buf += chunk
        if len(buf) > 65536:
            return None, b""
    head, rest = buf.split(b"\r\n\r\n", 1)
    return head, rest


def respond(sock, status, text):
    body = text.encode()
    sock.sendall(f"HTTP/1.1 {status}\r\nContent-Type: text/plain\r\nContent-Length: {len(body)}\r\nConnection: close\r\n\r\n".encode() + body)


def pump(src, dst):
    try:
        while True:
            data = src.recv(65536)
            if not data:
                break
            dst.sendall(data)
    except OSError:
        pass
    finally:
        for s in (src, dst):
            try:
                s.shutdown(socket.SHUT_RDWR)
            except OSError:
                pass


def handle(client, cfg, auth):
    try:
        client.settimeout(30)
        head, rest = read_head(client)
        if head is None:
            return
        lines = head.decode("latin-1").split("\r\n")
        m = re.match(r"^(\w+) (\S+) (HTTP/1\.[01])$", lines[0])
        if not m:
            respond(client, "400 Bad Request", "bad request")
            return
        method, path, version = m.groups()
        prefix = "/" + cfg["secret"]
        if not (path == prefix + "/mcp" or path.startswith(prefix + "/mcp?")):
            log(f"404 {method} {path[:40]!r}")
            respond(client, "404 Not Found", "not found")
            return
        ua = next((l.split(":", 1)[1].strip() for l in lines[1:] if l.lower().startswith("user-agent:")), "-")
        log(f"relay {method} /<secret>/mcp ua={ua[:60]!r}")
        new_path = path[len(prefix):]
        # One request per connection: only the first request on a connection is rewritten, so force both sides to
        # close after it instead of letting the Funnel proxy reuse the connection for a request we'd relay raw.
        headers = [l for l in lines[1:] if l and not l.lower().startswith(("host:", "authorization:", "connection:"))]
        headers.append("Host: " + cfg["phone"])
        headers.append("Authorization: " + auth)
        headers.append("Connection: close")
        host, port = cfg["phone"].rsplit(":", 1)
        upstream = socket.create_connection((host, int(port)), timeout=15)
        upstream.sendall((f"{method} {new_path} {version}\r\n" + "\r\n".join(headers) + "\r\n\r\n").encode("latin-1") + rest)
        client.settimeout(None)
        upstream.settimeout(None)
        t = threading.Thread(target=pump, args=(client, upstream), daemon=True)
        t.start()
        pump(upstream, client)
        t.join(timeout=1)
    except Exception as e:  # keep serving
        log(f"502 phone not reachable: {e}")
        try:
            respond(client, "502 Bad Gateway", f"phone not reachable: {e}")
        except OSError:
            pass
    finally:
        try:
            client.close()
        except OSError:
            pass


def main():
    cfg = load_config()
    auth = bearer_token()
    srv = socket.socket(socket.AF_INET, socket.SOCK_STREAM)
    srv.setsockopt(socket.SOL_SOCKET, socket.SO_REUSEADDR, 1)
    srv.bind(("127.0.0.1", int(cfg["listen"])))
    srv.listen(16)
    print(f"pantry funnel relay on 127.0.0.1:{cfg['listen']} -> {cfg['phone']}; path /<secret>/mcp", flush=True)
    while True:
        c, _ = srv.accept()
        threading.Thread(target=handle, args=(c, cfg, auth), daemon=True).start()


if __name__ == "__main__":
    if len(sys.argv) > 1 and sys.argv[1] == "--print-url":
        cfg = load_config()
        print(f"/{cfg['secret']}/mcp")
    else:
        main()
