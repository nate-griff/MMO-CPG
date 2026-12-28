#!/usr/bin/env python3
"""Test-only stand-in between the Minecraft mod and a real vault.

The mod talks to :8080 as usual; requests are forwarded to the vault on :8082.
Under /__harness/ the play test can seed a player (no Discord needed), read the
vault's database, age a checkout session, and "crash the game" -- drop the
closing reconcile call and everything after it, which is what Alt+F4 looks like
from the vault's side. Never run this against a real vault.
"""
import hashlib
import json
import sqlite3
import sys
import time
import urllib.error
import urllib.request
from http.server import BaseHTTPRequestHandler, ThreadingHTTPServer

DB_PATH = sys.argv[1]
VAULT = "http://127.0.0.1:8082"
PLAYER = "playtest-player"
DASHBOARD_TOKEN = "playtest-dashboard-token"  # throwaway, only ever valid on this runner
ADMIN_TOKEN_FILE = sys.argv[2] if len(sys.argv) > 2 else None
# One-shot faults: each applies to the next matching request only.
FAULTS = ("delay-claim", "delay-preview", "blank-claim", "fail-reconcile",
          "delay-create", "delay-reconcile", "delay-link", "delay-import")
state = {"crash_armed": False, "dead": False, "faults": set()}


def db():
    conn = sqlite3.connect(DB_PATH, timeout=10)
    conn.row_factory = sqlite3.Row
    return conn


def seed():
    digest = hashlib.sha256(DASHBOARD_TOKEN.encode()).hexdigest()
    with db() as c:
        c.execute("INSERT OR IGNORE INTO players (id, discord_id, username) VALUES (?, 'playtest', 'playtest')", (PLAYER,))
        c.execute("INSERT OR IGNORE INTO wallets (player_id, balance) VALUES (?, 1000)", (PLAYER,))
        c.execute("INSERT OR IGNORE INTO vault_capacities (player_id, slots) VALUES (?, 25)", (PLAYER,))
        c.execute("INSERT OR IGNORE INTO adapter_tokens (token_hash, player_id, label) VALUES (?, ?, 'playtest')", (digest, PLAYER))


class Handler(BaseHTTPRequestHandler):
    protocol_version = "HTTP/1.1"

    def log_message(self, fmt, *args):
        sys.stderr.write("%s %s\n" % (self.log_date_time_string(), fmt % args))

    def reply(self, status, body=b"", content_type="application/json"):
        self.send_response(status)
        self.send_header("Content-Type", content_type)
        self.send_header("Content-Length", str(len(body)))
        self.end_headers()
        self.wfile.write(body)

    def json(self, value):
        self.reply(200, json.dumps(value).encode())

    def control(self, path):
        if path == "/__harness/seed":
            seed()
            return self.json({"ok": True})
        if path == "/__harness/reset":  # empty the vault between scenarios
            with db() as c:
                c.execute("DELETE FROM canonical_items")
                c.execute("DELETE FROM checkout_sessions")
            state.update(crash_armed=False, dead=False, faults=set())
            return self.json({"ok": True})
        if path[len("/__harness/"):] in FAULTS:
            state["faults"].add(path[len("/__harness/"):])
            return self.json({"ok": True})
        if path == "/__harness/rich":
            with db() as c:
                c.execute("UPDATE wallets SET balance = 1000000 WHERE player_id = ?", (PLAYER,))
            return self.json({"ok": True})
        if path == "/__harness/admin-session":
            with open(ADMIN_TOKEN_FILE) as f:
                return self.reply(200, f.read().strip().encode(), "text/plain")
        if path == "/__harness/arm-crash":
            state.update(crash_armed=True, dead=False)
            return self.json({"ok": True})
        if path == "/__harness/age-session":
            with db() as c:
                c.execute("UPDATE checkout_sessions SET started_at = datetime('now', '-2 hours') WHERE status = 'Active'")
                c.execute("UPDATE checkout_sessions SET last_heartbeat_at = datetime('now', '-2 hours') "
                          "WHERE status = 'Active' AND last_heartbeat_at IS NOT NULL")
            return self.json({"ok": True})
        if path == "/__harness/state":
            with db() as c:
                items = [dict(r) for r in c.execute(
                    "SELECT origin_item_id, quantity, vault_state FROM canonical_items ORDER BY origin_item_id")]
                sessions = [dict(r) for r in c.execute(
                    "SELECT id, status, last_heartbeat_at IS NOT NULL AS heartbeated FROM checkout_sessions ORDER BY rowid")]
                wallet = c.execute("SELECT balance FROM wallets WHERE player_id = ?", (PLAYER,)).fetchone()[0]
            # One line per row, so the Java side needs no JSON library.
            lines = ["dead=%d" % state["dead"], "wallet=%d" % wallet,
                     "faults=%s" % ",".join(sorted(state["faults"]))]
            lines += ["item=%s,%d,%s" % (i["origin_item_id"], i["quantity"], i["vault_state"]) for i in items]
            lines += ["session=%s,%d,%s" % (s["status"], s["heartbeated"], s["id"]) for s in sessions]
            return self.reply(200, "\n".join(lines).encode(), "text/plain")
        return self.reply(404)

    def take(self, fault, suffix):
        if fault in state["faults"] and self.path.endswith(suffix):
            state["faults"].discard(fault)
            self.log_message("FAULT %s on %s", fault, self.path)
            return True
        return False

    def forward(self):
        length = int(self.headers.get("Content-Length") or 0)
        body = self.rfile.read(length) if length else None
        if self.path.startswith("/__harness/"):
            return self.control(self.path)
        if state["crash_armed"] and self.path.endswith("/reconcile"):
            state.update(crash_armed=False, dead=True)
        if state["dead"]:
            self.log_message("DROPPED (game is 'dead') %s %s", self.command, self.path)
            self.close_connection = True
            return
        if self.take("blank-claim", "/claim"):
            return self.reply(200, b"{}")
        if self.take("fail-reconcile", "/reconcile"):
            return self.reply(500, b"injected failure", "text/plain")
        # Under the mod's 10 s request timeout.
        if (self.take("delay-claim", "/claim") or self.take("delay-preview", "/import/preview")
                or self.take("delay-create", "/api/sessions") or self.take("delay-reconcile", "/reconcile")
                or self.take("delay-link", "/link/start") or self.take("delay-import", "/items/import")):
            time.sleep(9)
        req = urllib.request.Request(VAULT + self.path, data=body, method=self.command)
        for name in ("Authorization", "Content-Type", "Cookie"):
            if self.headers.get(name):
                req.add_header(name, self.headers[name])
        try:
            with urllib.request.urlopen(req, timeout=20) as res:
                self.reply(res.status, res.read(), res.headers.get("Content-Type", "application/json"))
        except urllib.error.HTTPError as err:
            self.reply(err.code, err.read(), err.headers.get("Content-Type", "text/plain"))

    do_GET = do_POST = forward


ThreadingHTTPServer(("127.0.0.1", 8080), Handler).serve_forever()
