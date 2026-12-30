// The record of what administrators changed, at /admin/log.
import assert from "node:assert/strict";
import { randomInt, randomUUID } from "node:crypto";
import { before, test } from "node:test";
import { adminDiscordId, api, makeAdmin, makeItem, makePlayer, makeSession, one, sql } from "./harness.mjs";

let admin;
before(async () => {
  admin = (await makeAdmin()).session;
});

const send = (method, path, options = {}) => api(method, path, { admin: true, session: admin, ...options });
const newest = async () => (await one("SELECT COALESCE(MAX(id), 0) AS id FROM admin_log")).id;

/** Sends one change and returns what it added to the log, oldest first. */
async function logged(method, path, body, status = 200) {
  const from = await newest();
  const response = await send(method, path, { body });
  assert.equal(response.status, status, `${method} ${path}: ${JSON.stringify(response.body)}`);
  const entries = (await send("GET", "/admin/log")).body.filter((entry) => entry.id > from).reverse();
  return { response, entries };
}

/** The same for a change that must add exactly one entry. */
async function entry(method, path, body) {
  const { response, entries } = await logged(method, path, body);
  assert.equal(entries.length, 1, `${method} ${path}: ${JSON.stringify(entries)}`);
  assert.equal(entries[0].adminDiscordId, adminDiscordId);
  assert.ok(!Number.isNaN(Date.parse(entries[0].at)), entries[0].at);
  return { response, action: entries[0].action, detail: entries[0].detail };
}

test("only an administrator may read the log", async () => {
  const session = await makeSession((await makePlayer()).id);
  assert.equal((await api("GET", "/admin/log", { admin: true })).status, 401);
  assert.equal((await api("GET", "/admin/log", { admin: true, session })).status, 403);
  // The player host has no such route, so it answers with the player app.
  assert.ok(!Array.isArray((await api("GET", "/admin/log", { session })).body));
});

test("a save of prices or the catalog says what changed", async () => {
  const game = `game-${randomUUID()}`;
  const item = `Thing${randomUUID().replaceAll("-", "")}`;
  const listing = { category: "Material", subcategory: item, sellPrice: 1, buyPrice: 2 };
  let saved = await entry("PUT", `/admin/shop/${game}`, [listing]);
  assert.deepEqual([saved.action, saved.detail], [`Saved the ${game} shop listings`, `added ${item}`]);
  saved = await entry("PUT", `/admin/shop/${game}`, [{ ...listing, buyPrice: 9 }]);
  assert.equal(saved.detail, `changed ${item} (buyPrice 2 -> 9)`);
  saved = await entry("PUT", `/admin/shop/${game}`, []);
  assert.equal(saved.detail, `removed ${item}`);

  const mapping = { nativeItemId: "x:thing", category: "Material", subcategory: item, baseTier: 1 };
  saved = await entry("PUT", `/admin/game-item-mappings/${game}`, [mapping]);
  assert.deepEqual([saved.action, saved.detail], [`Saved the ${game} item catalog`, "added x:thing"]);
  saved = await entry("PUT", `/admin/game-item-mappings/${game}`, [{ ...mapping, baseTier: 3 }]);
  assert.equal(saved.detail, "changed x:thing (baseTier 1 -> 3)");

  const config = (await send("GET", "/admin/economy-config")).body;
  saved = await entry("PUT", "/admin/economy-config", { ...config, maxSlots: config.maxSlots + 1 });
  assert.equal(saved.detail, `maxSlots ${config.maxSlots} -> ${config.maxSlots + 1}`);
  await entry("PUT", "/admin/economy-config", config);
});

test("adding, changing and ending a game server is logged without its secret", async () => {
  const added = await entry("POST", "/admin/servers", { name: "Logged", gameId: "minecraft" });
  const { id, secret } = added.response.body;
  const rotated = await entry("POST", `/admin/servers/${id}/rotate`);
  const revoked = await entry("POST", `/admin/servers/${id}/revoke`);
  assert.deepEqual(
    [added.action, rotated.action, revoked.action],
    ["Added a game server", "Changed a game server's secret", "Revoked a game server"],
  );
  for (const { detail } of [added, rotated, revoked]) assert.equal(detail, `Logged (minecraft), ${id}`);
  const everything = JSON.stringify((await send("GET", "/admin/log")).body);
  for (const hidden of [secret, rotated.response.body.secret]) assert.ok(!everything.includes(hidden));
});

test("settling a locked item is logged", async () => {
  const player = await makePlayer();
  const id = await makeItem(player, { vaultState: "Locked", quantity: 2 });
  const settled = await entry("POST", `/admin/locked-items/${id}/resolve`, { action: "discard" });
  assert.deepEqual([settled.action, settled.detail], ["Discarded a locked item", `2 x Iron Sword, item ${id}, player ${player.id}`]);
});

test("changes to mods and players are logged once, and only when something changed", async () => {
  await sql(["DELETE FROM unblocked_mods"]);
  const mod = "/admin/mods/stardew/DLX.QuickSave";
  assert.equal((await entry("POST", `${mod}/unblock`)).action, "Unblocked a mod");
  assert.deepEqual((await logged("POST", `${mod}/unblock`)).entries, []);
  assert.equal((await entry("POST", `${mod}/block`)).action, "Blocked a mod");

  const discordId = String(randomInt(1e14, 2e14));
  const allowed = await entry("POST", "/admin/players", { discordId });
  assert.deepEqual([allowed.action, allowed.detail], ["Allowed a player", `Discord ID ${discordId}`]);
  assert.deepEqual((await logged("POST", "/admin/players", { discordId })).entries, []);
  assert.equal((await entry("DELETE", `/admin/players/${discordId}`)).action, "Removed a player");
  await sql(["INSERT INTO access_requests (discord_id, username) VALUES (?, 'x')", discordId]);
  assert.equal((await entry("DELETE", `/admin/access-requests/${discordId}`)).action, "Dismissed an access request");
});

test("a refused change adds nothing", async () => {
  assert.deepEqual((await logged("PUT", "/admin/economy-config", {}, 400)).entries, []);
  assert.deepEqual((await logged("POST", "/admin/servers/nobody/revoke", undefined, 404)).entries, []);
  assert.deepEqual((await logged("DELETE", "/admin/players/1", undefined, 404)).entries, []);
});
