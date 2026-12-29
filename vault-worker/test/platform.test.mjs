// Behaviour every route shares.
import assert from "node:assert/strict";
import { test } from "node:test";
import { api, isGo, makePlayer, makeSession, sql } from "./harness.mjs";

test("healthz answers ok", async () => {
  const response = await api("GET", "/healthz");
  assert.equal(response.status, 200);
  assert.equal(response.body, "ok");
});

test("every player answer advertises request keys", async () => {
  for (const [method, path] of [["GET", "/healthz"], ["GET", "/api/players/me"], ["GET", "/api/nothing"]]) {
    assert.equal((await api(method, path)).headers.get("x-request-keys"), "1", path);
  }
});

test("an unknown /api path is a plain 404 to a known caller, so a mod can tell an older vault", async () => {
  const player = await makePlayer();
  for (const path of ["/api", "/api/nothing"]) {
    assert.equal((await api("GET", path, { token: player.token })).status, 404, path);
    assert.equal((await api("GET", path)).status, 401, path);
  }
});

test("a wrong method on a known route is 405", async () => {
  assert.equal((await api("DELETE", "/healthz")).status, 405);
  assert.equal((await api("GET", "/auth/logout")).status, 405);
});

test("other paths serve the app of that host", async () => {
  assert.equal((await api("GET", "/some/page")).status, 200);
});

test("each host serves its own app only", { skip: isGo && "the dashboard is not built into this Go vault" }, async () => {
  for (const path of ["/", "/admin", "/admin/", "/admin.html", "/index.html", "/some/page"]) {
    assert.match((await api("GET", path)).body, /player app/, path);
    assert.match((await api("GET", path, { admin: true })).body, /admin app/, path);
  }
});

test("the database refuses a row for a player who does not exist", async () => {
  await assert.rejects(sql(["INSERT INTO wallets (player_id) VALUES ('nobody')"]), /FOREIGN KEY constraint failed/);
});

test("reading from another site is allowed", async () => {
  const session = await makeSession((await makePlayer()).id);
  assert.equal((await api("GET", "/api/players/me", { session, headers: { "Sec-Fetch-Site": "cross-site" } })).status, 200);
});

test("cross-site writes are refused before anything else", async () => {
  const player = await makePlayer();
  const session = await makeSession(player.id);
  const post = (headers) => api("POST", "/api/games/minecraft/eligibility", { session, headers });
  assert.equal((await post({ Origin: "https://evil.example" })).status, 403);
  assert.equal((await post({ "Sec-Fetch-Site": "cross-site" })).status, 403);
  assert.equal((await post({ "Sec-Fetch-Site": "same-site", Origin: "https://evil.example" })).status, 403);
});

test("signing out without a session is fine", async () => {
  assert.equal((await api("POST", "/auth/logout")).status, 204);
});
