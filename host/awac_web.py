"""Serve the mobile dashboard and relay the installed AWAC desktop bridge."""

import hashlib
import hmac
import json
import os
import secrets
import subprocess
import sys
import threading
import time
from http.cookies import SimpleCookie
from http.server import BaseHTTPRequestHandler, ThreadingHTTPServer
from pathlib import Path
from urllib.parse import parse_qs, urlsplit


FRONTEND = Path(__file__).with_name("dashboard.html")
AWAC_HOME = Path(os.environ["LOCALAPPDATA"]) / "AWAC"
ACTIONS = {
    "normal", "maintenance", "acquire", "release", "ai-enable", "ai-disable",
    "residency-load", "residency-load-64k", "residency-load-128k", "residency-unload",
}


class AwacServer(ThreadingHTTPServer):
    def __init__(self, origin, login, secret, bridge):
        self.origin = origin
        self.login = login
        self.secret = secret
        self.session = hmac.digest(self.secret.encode(), b"awac-web-session", "sha256").hex()
        self.bridge = bridge
        self.bridge_lock = threading.Lock()
        self.command_lock = threading.Lock()
        self.observation = None
        self.observed_at = 0
        self.command_status = None
        super().__init__(("127.0.0.1", 28895), Handler)

    def invoke(self, *args):
        timeout = 8 if args[0] == "observe" else 615 if args[1].startswith("ai-") else 105
        result = subprocess.run(
            [sys.executable, "-I", "-B", str(self.bridge), *args],
            stdout=subprocess.PIPE, stderr=subprocess.DEVNULL, text=True,
            encoding="utf-8", timeout=timeout, creationflags=subprocess.CREATE_NO_WINDOW,
        )
        data = json.loads(result.stdout)
        if not isinstance(data, dict):
            raise ValueError("Unexpected AWAC response")
        return data

    def observe(self):
        with self.bridge_lock:
            if time.monotonic() - self.observed_at >= 3:
                try:
                    self.observation = self.invoke("observe")
                except (OSError, ValueError, subprocess.TimeoutExpired):
                    self.observation = {"state": "Disconnected", "ready": False, "details": {}}
                self.observed_at = time.monotonic()
            return self.observation

    def run_command(self, action):
        try:
            self.command_status = self.invoke("command", action)
        except (OSError, ValueError, subprocess.TimeoutExpired):
            self.command_status = {"ok": False, "message": "Request unconfirmed. Check the controller before retrying."}
        finally:
            self.command_lock.release()


class Handler(BaseHTTPRequestHandler):
    def setup(self):
        super().setup()
        self.connection.settimeout(10)

    def log_message(self, format, *args):
        pass

    def reply(self, status, data, content_type="application/json; charset=utf-8", cookie=None):
        if not isinstance(data, bytes):
            data = json.dumps(data).encode()
        self.send_response(status)
        self.send_header("Content-Type", content_type)
        self.send_header("Content-Length", str(len(data)))
        self.send_header("Cache-Control", "no-store")
        self.send_header("X-Content-Type-Options", "nosniff")
        self.send_header("X-Frame-Options", "DENY")
        self.send_header("Referrer-Policy", "no-referrer")
        if cookie:
            self.send_header("Set-Cookie", cookie)
        self.end_headers()
        try:
            self.wfile.write(data)
        except (ConnectionError, TimeoutError):
            pass

    def identify(self):
        supplied = self.headers.get_all("Tailscale-User-Login", [])
        return supplied == [self.server.login]

    def authenticated(self):
        if not self.identify():
            self.reply(403, {"message": "Use the AWAC owner's Tailscale account."})
            return False
        cookie = SimpleCookie()
        cookie.load(self.headers.get("Cookie", ""))
        value = cookie["awac_session"].value if "awac_session" in cookie else ""
        bearer = self.headers.get("Authorization", "")
        if hmac.compare_digest(value.encode(), self.server.session.encode()) or hmac.compare_digest(
            bearer.encode(), ("Bearer " + self.server.secret).encode()
        ):
            return True
        self.reply(401, {"message": "Sign in to AWAC on your phone."})
        return False

    def do_GET(self):
        path = urlsplit(self.path)
        if not self.authenticated():
            return
        if path.path in ("/", "/api/frontend"):
            data = FRONTEND.read_bytes()
            digest = hashlib.sha256(data).hexdigest()
            match = parse_qs(path.query).get("sha256")
            if path.path == "/api/frontend":
                self.reply(200, {"sha256": digest})
            elif match and match != [digest]:
                self.reply(409, {"message": "Dashboard changed during download."})
            else:
                self.reply(200, data, "text/html; charset=utf-8")
        elif path.path == "/api/status":
            self.reply(200, {**self.server.observe(), "command": self.server.command_status})
        elif path.path == "/api/events":
            previous = parse_qs(path.query).get("after", [""])[0]
            deadline = time.monotonic() + 22
            while True:
                status = self.server.observe()
                state = status.get("state", "Disconnected")
                ai = status["details"].get("AI availability", "Unavailable")
                model = status.get("residency", {}).get("state", "unavailable")
                summary = f"Controller {state} · AI {ai} · 27B {model}"
                digest = hashlib.sha256(summary.encode()).hexdigest()
                if previous != digest or time.monotonic() >= deadline:
                    self.reply(200, {"id": digest, "summary": summary})
                    return
                time.sleep(3)
        else:
            self.reply(404, {})

    def do_POST(self):
        if self.path == "/api/session":
            if not self.authenticated():
                return
            self.reply(200, {}, cookie=f"awac_session={self.server.session}; Path=/; Secure; HttpOnly; SameSite=Strict")
            return
        if self.path != "/api/command":
            self.reply(404, {})
            return
        if not self.authenticated():
            return
        if self.headers.get("Origin") != self.server.origin:
            self.reply(403, {"message": "The request must originate from the AWAC dashboard."})
            return
        try:
            lengths = self.headers.get_all("Content-Length", [])
            if self.headers.get("Transfer-Encoding") or len(lengths) != 1:
                raise ValueError()
            length = int(lengths[0])
            if not 1 <= length <= 256 or self.headers.get("Content-Type") != "application/json":
                raise ValueError()
            action = json.loads(self.rfile.read(length))["action"]
            if not isinstance(action, str) or action not in ACTIONS:
                raise ValueError()
        except (ValueError, TypeError, KeyError, TimeoutError):
            self.reply(400, {"message": "Unsupported controller command."})
            return
        if not self.server.command_lock.acquire(blocking=False):
            self.reply(409, {"message": "An AWAC request is already pending."})
            return
        self.server.command_status = {"pending": True, "message": "Waiting for AWAC to acknowledge the request."}
        threading.Thread(target=self.server.run_command, args=(action,), daemon=True).start()
        self.reply(202, self.server.command_status)


def installed_bridge():
    powershell = Path(os.environ["SystemRoot"]) / "System32/WindowsPowerShell/v1.0/powershell.exe"
    result = subprocess.run(
        [str(powershell), "-NoProfile", "-NonInteractive", "-Command",
         "Get-Process AWAC -ErrorAction SilentlyContinue | Select-Object -First 1 -ExpandProperty Path"],
        capture_output=True, text=True, timeout=8, creationflags=subprocess.CREATE_NO_WINDOW,
    )
    if result.stdout.strip():
        bridge = Path(result.stdout.strip()).parent / "Client/bridge.py"
        if bridge.is_file():
            return bridge
    candidates = list((AWAC_HOME / "Desktop").glob("*/Client/bridge.py"))
    if not candidates:
        raise RuntimeError("Installed AWAC desktop bridge not found")
    return max(candidates, key=lambda path: path.parents[1].stat().st_mtime)


def main():
    tailscale = Path(os.environ["ProgramFiles"]) / "Tailscale/tailscale.exe"
    tailnet = json.loads(subprocess.check_output(
        [str(tailscale), "status", "--json"], timeout=8, creationflags=subprocess.CREATE_NO_WINDOW,
    ))
    owner = tailnet["User"][str(tailnet["Self"]["UserID"])]["LoginName"]
    origin = "https://" + tailnet["Self"]["DNSName"].rstrip(".") + ":9443"
    key_file = AWAC_HOME / "Mobile/access-key.txt"
    key_file.parent.mkdir(exist_ok=True)
    try:
        with key_file.open("x", encoding="ascii") as new_key:
            new_key.write(secrets.token_urlsafe(24))
    except FileExistsError:
        pass
    key = key_file.read_text(encoding="ascii").strip()
    if len(key) < 32:
        raise RuntimeError("AWAC access key is missing or invalid")
    AwacServer(origin, owner, key, installed_bridge()).serve_forever()


if __name__ == "__main__":
    main()
