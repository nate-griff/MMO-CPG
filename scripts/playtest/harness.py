#!/usr/bin/env python3
"""Test-only stand-in between the Minecraft mod and a real vault.

The vault is the Worker under wrangler dev (`run.mjs --serve` on :8082). The mod
talks to :8080 as usual, and the test's admin calls go to :8081; both are
forwarded to it under the matching host name. Under /__harness/ the play test can
seed a player (no Discord needed), read the vault's database, age a checkout
session, and "crash the game" -- drop the closing reconcile call and everything
after it, which is what Alt+F4 looks like from the vault's side. Never run this
against a real vault.
"""
import hashlib
import json
import secrets
import sys
import threading
import time
import urllib.error
import urllib.request
from http.server import BaseHTTPRequestHandler, ThreadingHTTPServer

# One port, told apart by host name: the player surface and the admin surface.
VAULT = "http://127.0.0.1:8082"
ADMIN_VAULT = "http://localhost:8082"
PLAYER = "playtest-player"
DASHBOARD_TOKEN = "playtest-dashboard-token"  # throwaway, only ever valid on this runner
# The test vault's administrator, so one session does the dashboard's and the admin's part.
ADMIN_DISCORD_ID = "test-admin"
# One-shot faults: each applies to the next matching request only.
FAULTS = ("delay-claim", "delay-preview", "blank-claim", "fail-reconcile",
          "delay-create", "delay-reconcile", "delay-link", "delay-import")
state = {"crash_armed": False, "dead": False, "faults": set(), "lose": 0, "refuse": 0}
# Calls that take items out of the game, whose answers the play test loses.
KEYED = ("/items/import", "/sell-direct")


def sql(*statements):
    """Runs [query, *params] statements in one transaction and returns each one's rows."""
    body = json.dumps({"statements": [list(statement) for statement in statements]}).encode()
    request = urllib.request.Request(VAULT + "/__test/sql", body, {"Content-Type": "application/json"})
    with urllib.request.urlopen(request, timeout=10) as answer:
        return json.load(answer)["results"]


def digest(value):
    return hashlib.sha256(value.encode()).hexdigest()


def seed():
    sql(["INSERT OR IGNORE INTO players (id, discord_id, username) VALUES (?, ?, 'playtest')", PLAYER, ADMIN_DISCORD_ID],
        ["INSERT OR IGNORE INTO wallets (player_id, balance) VALUES (?, 1000)", PLAYER],
        ["INSERT OR IGNORE INTO vault_capacities (player_id, slots) VALUES (?, 25)", PLAYER],
        ["INSERT OR IGNORE INTO adapter_tokens (token_hash, player_id, label) VALUES (?, ?, 'playtest')",
         digest(DASHBOARD_TOKEN), PLAYER])


def admin_session():
    """A dashboard sign-in for the player, as Discord would have made one."""
    token = secrets.token_hex(32)
    sql(["INSERT INTO web_sessions (token_hash, player_id, expires_at) VALUES (?, ?, datetime('now', '+1 day'))",
         digest(token), PLAYER])
    return token


class Handler(BaseHTTPRequestHandler):
    protocol_version = "HTTP/1.1"

    def log_message(self, fmt, *args):
        sys.stderr.write("%s %s\n" % (self.log_date_time_string(), fmt % args))

    def reply(self, status, body=b"", content_type="application/json", keys=None):
        self.send_response(status)
        if keys:
            self.send_header("X-Request-Keys", keys)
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
            sql(["DELETE FROM canonical_items"], ["DELETE FROM checkout_sessions"])
            state.update(crash_armed=False, dead=False, faults=set(), lose=0, refuse=0)
            return self.json({"ok": True})
        # lose/N: the vault acts on the next N keyed calls but the answer is lost.
        # refuse/N: the next N never reach the vault at all.
        for kind in ("lose", "refuse"):
            if path.startswith("/__harness/%s/" % kind):
                state[kind] = int(path.rsplit("/", 1)[1])
                return self.json({"ok": True})
        if path[len("/__harness/"):] in FAULTS:
            state["faults"].add(path[len("/__harness/"):])
            return self.json({"ok": True})
        if path == "/__harness/unknown-enchant":  # as if a newer game had enchanted the sword
            sql(["UPDATE canonical_items SET tags_json = ? WHERE origin_item_id = 'minecraft:iron_sword'",
                 json.dumps(["enchant:sharpness:3", "enchant:not_a_real_enchantment:2"])])
            return self.json({"ok": True})
        if path == "/__harness/coal-only-shop":
            sql(["DELETE FROM shop_listings WHERE subcategory != 'Coal'"])
            return self.json({"ok": True})
        if path == "/__harness/rich":
            sql(["UPDATE wallets SET balance = 1000000 WHERE player_id = ?", PLAYER])
            return self.json({"ok": True})
        if path == "/__harness/admin-session":
            return self.reply(200, admin_session().encode(), "text/plain")
        if path == "/__harness/arm-crash":
            state.update(crash_armed=True, dead=False)
            return self.json({"ok": True})
        if path == "/__harness/age-session":
            sql(["UPDATE checkout_sessions SET started_at = datetime('now', '-2 hours') WHERE status = 'Active'"],
                ["UPDATE checkout_sessions SET last_heartbeat_at = datetime('now', '-2 hours') "
                 "WHERE status = 'Active' AND last_heartbeat_at IS NOT NULL"])
            return self.json({"ok": True})
        if path == "/__harness/state":
            items, sessions, wallets = sql(
                ["SELECT origin_item_id, quantity, vault_state FROM canonical_items ORDER BY origin_item_id"],
                ["SELECT id, status, last_heartbeat_at IS NOT NULL AS heartbeated FROM checkout_sessions ORDER BY rowid"],
                ["SELECT balance FROM wallets WHERE player_id = ?", PLAYER])
            wallet = wallets[0]["balance"]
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
        if self.path.endswith("/link/start"):
            self.log_message("LINKBODY %s", (body or b"").decode(errors="replace"))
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
        keyed = self.path.endswith(KEYED)
        if keyed and state["refuse"] > 0:
            state["refuse"] -= 1
            self.log_message("REFUSED %s (key %s)", self.path, self.headers.get("Idempotency-Key"))
            self.close_connection = True
            return
        vault = ADMIN_VAULT if self.server.server_port == 8081 else VAULT
        req = urllib.request.Request(vault + self.path, data=body, method=self.command)
        for name in ("Authorization", "Content-Type", "Cookie", "Idempotency-Key"):
            if self.headers.get(name):
                req.add_header(name, self.headers[name])
        try:
            with urllib.request.urlopen(req, timeout=20) as res:
                data = res.read()
                if keyed and state["lose"] > 0:
                    state["lose"] -= 1
                    self.log_message("LOST answer to %s (key %s)", self.path, self.headers.get("Idempotency-Key"))
                    self.close_connection = True
                    return
                self.reply(res.status, data, res.headers.get("Content-Type", "application/json"),
                           res.headers.get("X-Request-Keys"))
        except urllib.error.HTTPError as err:
            self.reply(err.code, err.read(), err.headers.get("Content-Type", "text/plain"),
                       err.headers.get("X-Request-Keys"))

    do_GET = do_POST = forward


admin = ThreadingHTTPServer(("127.0.0.1", 8081), Handler)
threading.Thread(target=admin.serve_forever, daemon=True).start()
ThreadingHTTPServer(("127.0.0.1", 8080), Handler).serve_forever()
