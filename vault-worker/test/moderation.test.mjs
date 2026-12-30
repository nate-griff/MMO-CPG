// A player's history, and suspension (src/routes/moderation.ts).
import assert from "node:assert/strict";
import { before, test } from "node:test";
import { adminDiscordId, api, approve, makeAdmin, makeItem, makePlayer, makeServer, makeSession, one, sql } from "./harness.mjs";

let admin;
let adminPlayer;
before(async () => {
  const signedIn = await makeAdmin();
  admin = signedIn.session;
  adminPlayer = signedIn.id;
});

const send = (method, path, options = {}) => api(method, path, { admin: true, session: admin, ...options });
const suspend = (player, reason) => send("POST", `/admin/accounts/${player.id}/suspend`, { body: { reason } });
const lift = (player) => send("POST", `/admin/accounts/${player.id}/lift`);
const wallet = (auth) => api("GET", "/api/players/me/wallet", auth);
const lastLog = () => one("SELECT action, detail FROM admin_log ORDER BY id DESC LIMIT 1");

test("moderation is for administrators only", async () => {
  const player = await makePlayer();
  const session = await makeSession(player.id);
  for (const [method, path] of [["GET", `/admin/accounts/${player.id}`], ["POST", `/admin/accounts/${player.id}/suspend`], ["POST", `/admin/accounts/${player.id}/lift`]]) {
    assert.equal((await api(method, path, { admin: true })).status, 401);
    assert.equal((await api(method, path, { admin: true, session })).status, 403);
  }
});

test("a player's history shows their items and what each trade was for", async () => {
  const player = await makePlayer({ balance: 100_000 });
  await makeItem(player, { quantity: 1 });
  const listing = await one("SELECT subcategory FROM shop_listings WHERE game_id = 'minecraft' AND subcategory = 'Coal'");
  const bought = await api("POST", "/api/shop/minecraft/buy", { token: player.token, body: { subcategory: listing.subcategory, quantity: 3 } });
  assert.equal(bought.status, 200, JSON.stringify(bought.body));

  const { status, body } = await send("GET", `/admin/accounts/${player.id}`);
  assert.equal(status, 200);
  assert.equal(body.suspension, null);
  assert.equal(body.balance, bought.body.balance);
  assert.deepEqual(body.items.map((item) => item.subcategory).sort(), ["Coal", "Sword"]);
  assert.deepEqual(
    body.transactions.map((t) => [t.reason, t.gameId, t.subcategory, t.quantity]),
    [["shop_buy", "minecraft", "Coal", 3]],
  );
  assert.equal((await send("GET", "/admin/accounts/nobody")).status, 404);
});

test("a suspended player cannot use the vault until it is lifted, and keeps everything", async () => {
  const player = await makePlayer({ balance: 40 });
  const item = await makeItem(player);
  const session = await makeSession(player.id);
  const server = await makeServer();
  await approve(server, player);
  const asServer = { server: { ...server, player: player.id } };

  assert.equal((await suspend(player, "griefing")).status, 200);
  assert.deepEqual(await lastLog(), { action: "Suspended a player", detail: `${player.id}, player ${player.id}: griefing` });
  assert.equal((await wallet({ token: player.token })).status, 403);
  assert.equal((await wallet(asServer)).status, 403);
  assert.equal((await wallet({ session })).status, 401);
  assert.equal((await wallet({ session: await makeSession(player.id) })).status, 401);
  const list = (await send("GET", "/admin/players")).body.players;
  assert.equal(list.find((p) => p.accountId === player.id).suspended, true);

  // Signing in again gives no session and asks for nothing.
  const login = await api("GET", "/auth/discord/login");
  const state = new URL(login.headers.get("location")).searchParams.get("state");
  const signedIn = await api("GET", `/auth/discord/callback?code=${player.discordId}&state=${state}`, {
    headers: { Cookie: `oauth_state=${state}`, "CF-Connecting-IP": `test-${player.id}` },
  });
  assert.equal(signedIn.status, 403);
  assert.match(signedIn.body, /Waiting for approval/);
  assert.equal(await one("SELECT discord_id FROM access_requests WHERE discord_id = ?", player.discordId), undefined);
  // Only the one made above by hand.
  assert.equal((await one("SELECT COUNT(*) AS n FROM web_sessions WHERE player_id = ?", player.id)).n, 1);

  assert.equal((await lift(player)).status, 200);
  assert.equal((await lift(player)).status, 404);
  assert.equal((await wallet({ token: player.token })).status, 200);
  assert.equal((await one("SELECT vault_state FROM canonical_items WHERE id = ?", item)).vault_state, "Stored");
});

test("items out in a game still come home from a suspended player", async () => {
  const player = await makePlayer();
  const item = await makeItem(player);
  const created = await api("POST", "/api/sessions", { token: player.token, body: { gameId: "minecraft", itemIds: [item] } });
  assert.equal(created.status, 200, JSON.stringify(created.body));
  await suspend(player, "");
  const closed = await api("POST", `/api/sessions/${created.body.id}/reconcile`, { token: player.token, body: { items: [] } });
  assert.equal(closed.status, 200);
  assert.equal((await one("SELECT vault_state FROM canonical_items WHERE id = ?", item)).vault_state, "Stored");
});

test("an administrator cannot be suspended", async () => {
  const response = await suspend({ id: adminPlayer }, "");
  assert.equal(response.status, 400);
  assert.equal((await one("SELECT discord_id FROM players WHERE id = ?", adminPlayer)).discord_id, adminDiscordId);
  await sql(["DELETE FROM suspensions"]);
});
