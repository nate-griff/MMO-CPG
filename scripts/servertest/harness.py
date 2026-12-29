#!/usr/bin/env python3
"""Test-only stand-in between a Minecraft server and a throwaway vault.

The server talks to :8080 and everything is passed on to the vault. Under
/__test/ the client game test (ServerRoundTripClientTest) approves a link as the
player would on the dashboard, reads the vault's database (through the test
vault's own /__test/sql), types on the server's
console, holds back an answer, and kills and starts the server. Never run it
against a real vault.

usage: harness.py <vault url> <session token file> <server command file> <server directory> <server log>
"""
import json
import os
import signal
import subprocess
import sys
import threading
import time
import urllib.error
import urllib.parse
import urllib.request
from http.server import BaseHTTPRequestHandler, ThreadingHTTPServer

VAULT, SESSION_FILE, COMMAND_FILE, SERVER_DIR, SERVER_LOG = sys.argv[1:6]
# What each fault holds back, and whether the vault still gets the first such request.
FAULTS = {"claim": ("/claim", True), "import": ("/items/import", True), "reconcile": ("/reconcile", False),
          "buy": ("/buy", True)}
HOP_BY_HOP = {"connection", "host", "content-length", "upgrade", "http2-settings", "transfer-encoding", "keep-alive"}

lock = threading.Lock()
state = {"fault": None, "held": 0, "passed": False, "release": threading.Event(), "bearer": 0, "imports": []}
server = None


def sql(*statements):
    """Runs statements in one transaction and returns each one's rows."""
    body = json.dumps({"statements": [[statement] for statement in statements]}).encode()
    request = urllib.request.Request(VAULT + "/__test/sql", body, {"Content-Type": "application/json"})
    with urllib.request.urlopen(request, timeout=10) as answer:
        return json.load(answer)["results"]


def vault_state():
    """One line for each fact, so that the test needs no JSON."""
    wallets, items, sessions = sql(
        "SELECT balance FROM wallets",
        "SELECT origin_item_id, quantity, vault_state, vouched_by FROM canonical_items ORDER BY origin_item_id",
        "SELECT status FROM checkout_sessions ORDER BY rowid")
    lines = ["wallet=%d" % wallets[0]["balance"]]
    lines += ["item=%s,%d,%s,%s" % (r["origin_item_id"], r["quantity"], r["vault_state"], r["vouched_by"])
              for r in items]
    lines += ["session=%s" % r["status"] for r in sessions]
    with lock:
        lines += ["held=%d" % state["held"], "bearer=%d" % state["bearer"],
                  "imports=%d,%d" % (len(state["imports"]), len(set(state["imports"])))]
    return "\n".join(lines)


def release():
    with lock:
        state["release"].set()
        state.update(fault=None, held=0, passed=False, release=threading.Event())


def approve(code):
    """As the dashboard does it: look at what the code is for, then confirm just that."""
    with open(SESSION_FILE) as f:
        cookie = "session=" + f.read().strip()

    def post(path, body):
        request = urllib.request.Request(VAULT + path, json.dumps(body).encode(),
                                         {"Content-Type": "application/json", "Cookie": cookie})
        with urllib.request.urlopen(request, timeout=10) as answer:
            return answer.read()

    seen = json.loads(post("/api/players/me/link-device/preview", {"code": code}))
    post("/api/players/me/link-device", {"code": code, "serverId": seen["serverId"], "subjectId": seen["subjectId"]})
    return "%s,%s" % (seen["serverName"], seen["subjectName"])


def start_server():
    global server
    with open(COMMAND_FILE, "rb") as f:
        command = [part.decode() for part in f.read().split(b"\0") if part]
    log = open(SERVER_LOG, "ab")
    seen = log.tell()
    server = subprocess.Popen(command, cwd=SERVER_DIR, stdin=subprocess.PIPE, stdout=log, stderr=log,
                              start_new_session=True)
    for _ in range(180):
        with open(SERVER_LOG, "rb") as f:
            f.seek(seen)
            if b"Done (" in f.read():
                return
        if server.poll() is not None:
            break
        time.sleep(1)
    raise RuntimeError("the server did not start")


def kill_server():
    """As a power cut would: nothing gets saved."""
    os.killpg(server.pid, signal.SIGKILL)
    server.wait()


class Handler(BaseHTTPRequestHandler):
    protocol_version = "HTTP/1.1"

    def log_message(self, fmt, *args):
        sys.stderr.write("%s %s\n" % (self.log_date_time_string(), fmt % args))

    def reply(self, status, body=b"", headers=()):
        self.send_response(status)
        for name, value in headers:
            if name.lower() not in HOP_BY_HOP | {"date", "server"}:
                self.send_header(name, value)
        self.send_header("Content-Length", str(len(body)))
        self.end_headers()
        self.wfile.write(body)

    def control(self):
        url = urllib.parse.urlparse(self.path)
        argument = urllib.parse.unquote(url.query)
        answer = "ok"
        match url.path.removeprefix("/__test/"):
            case "state":
                answer = vault_state()
            case "approve":
                answer = approve(argument)
            case "console":
                server.stdin.write(argument.encode() + b"\n")
                server.stdin.flush()
            case "empty-vault":
                sql("DELETE FROM canonical_items", "DELETE FROM checkout_sessions")
                with lock:
                    state["imports"].clear()
            case "hold":
                release()
                with lock:
                    state["fault"] = argument
            case "kill":
                kill_server()
                release()
            case "start":
                start_server()
            case _:
                return self.reply(404)
        self.reply(200, answer.encode())

    def hold(self):
        """Whether this request is held back, and whether the vault gets it first."""
        with lock:
            if state["fault"] is None:
                return None, False
            suffix, passes = FAULTS[state["fault"]]
            if self.command != "POST" or not self.path.endswith(suffix):
                return None, False
            first, state["passed"] = not state["passed"], True
            return state["release"], passes and first

    def handle_request(self):
        length = int(self.headers.get("Content-Length") or 0)
        body = self.rfile.read(length) if length else None
        if self.path.startswith("/__test/"):
            try:
                return self.control()
            except Exception as error:
                return self.reply(500, repr(error).encode())
        with lock:
            state["bearer"] += (self.headers.get("Authorization") or "").startswith("Bearer ")
            if self.path.endswith("/items/import"):
                state["imports"].append(self.headers.get("Idempotency-Key"))
        held, passes = self.hold()
        if held is None or passes:
            answer = self.forward(body)
        if held is not None:
            with lock:
                state["held"] += 1
            self.log_message("HELD %s", self.path)
            held.wait(300)
            self.close_connection = True
            return
        self.reply(*answer)

    def forward(self, body):
        request = urllib.request.Request(VAULT + self.path, body, method=self.command)
        for name, value in self.headers.items():
            if name.lower() not in HOP_BY_HOP:
                request.add_header(name, value)
        try:
            with urllib.request.urlopen(request, timeout=20) as answer:
                return answer.status, answer.read(), answer.headers.items()
        except urllib.error.HTTPError as error:
            return error.code, error.read(), error.headers.items()

    do_GET = do_POST = handle_request


try:
    start_server()
    ThreadingHTTPServer(("127.0.0.1", 8080), Handler).serve_forever()
finally:
    if server is not None and server.poll() is None:
        kill_server()
