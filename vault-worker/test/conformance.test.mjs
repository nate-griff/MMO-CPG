// Adapter conformance: the vault's half of the adapter requirements
// (docs/superpowers/specs/2026-12-28-adapter-requirements-design.md), over HTTP
// with a mod's token and no game. Each test is named for the rule it supports.
//
// A pass says the vault answers as the rules assume for that game's catalog. It
// does not say that an adapter follows the rules. docs/adapter-conformance.md
// lists what is covered, what is not, and how to add a game.
import assert from "node:assert/strict";
import { randomUUID } from "node:crypto";
import { before, describe, test } from "node:test";
import { api, itemRow, makePlayer, makeSession, makeToken, sql } from "./harness.mjs";
import { itemsOf } from "./seed-game.mjs";

const games = [
  {
    id: "minecraft",
    tool: "minecraft:diamond_sword", // a native id with durability, in an accepted category
    toolMax: 1561, // its full durability
    stack: "minecraft:coal", // a stackable native id, in an accepted category
    sellAs: "Coal", // the stack's shop subcategory
    enchant: "minecraft:sharpness", // any enchantment id the game can report
  },
  // A made-up game, to show that nothing here depends on Minecraft.
  { id: "conformance", tool: "conformance:blade", toolMax: 200, stack: "conformance:ore", sellAs: "Coal", enchant: "conformance:keen", seed },
  // Crops only: no tools, so nothing to wear or enchant. `other` is a second accepted native id.
  { id: "stardew", stack: "(O)24", other: "(O)190", sellAs: "Parsnip" },
];

function seed() {
  return sql(
    [`INSERT INTO import_rules (id, game_id, category, allowed, max_tier) VALUES
      ('conf-weapon', 'conformance', 'Weapon', 1, 10), ('conf-material', 'conformance', 'Material', 1, 10)`],
    // The made-up sword is Minecraft's iron sword under its own id. Its ore is a
    // variety of coal that no other game has.
    ["INSERT OR IGNORE INTO item_types (category, subcategory, material) VALUES ('Weapon', 'Sword', 'Iron'), ('Material', 'Coal', 'Coal')"],
    [`INSERT INTO game_item_mappings (id, game_id, native_item_id, category, subcategory, base_tier, material, max_durability) VALUES
      ('conf-blade', 'conformance', 'conformance:blade', 'Weapon', 'Sword', 4, 'Iron', 200),
      ('conf-ore', 'conformance', 'conformance:ore', 'Material', 'Coal', 1, 'Coal', NULL)`],
    [`INSERT INTO shop_listings (id, game_id, category, subcategory, sell_price, buy_price) VALUES
      ('conf-shop-ore', 'conformance', 'Material', 'Coal', 1, 2)`],
  );
}

/** A new player's linked adapter. It can only do what its token allows. */
async function link(game, options = {}) {
  const player = await makePlayer({ ...options, game: game.id });
  const post = (path, body) => api("POST", path, { token: player.token, body });
  const importItems = (...items) => post("/api/players/me/items/import", { gameId: game.id, items });
  const importOne = async (item) => {
    const answer = await importItems(item);
    assert.equal(answer.body.imported?.length, 1, JSON.stringify(answer.body));
    return answer.body.imported[0].id;
  };
  const checkout = (...itemIds) => post("/api/sessions", { gameId: game.id, itemIds });
  const claim = (id, claimId = "claim-1") => post(`/api/sessions/${id}/claim`, { claimId });
  return {
    player,
    post,
    importItems,
    importOne,
    importStack: () => importOne({ nativeItemId: game.stack, quantity: 5 }),
    preview: (...items) => post("/api/players/me/items/import/preview", { gameId: game.id, items }),
    checkout,
    claim,
    /** Checks the items out and claims the session. */
    async claimed(...itemIds) {
      const created = await checkout(...itemIds);
      assert.equal(created.status, 200, JSON.stringify(created.body));
      assert.equal((await claim(created.body.id)).status, 200);
      return created.body.id;
    },
    reconcile: (id, items = [], claimId = "claim-1") => post(`/api/sessions/${id}/reconcile`, { claimId, items }),
    read: (id) => api("GET", `/api/sessions/${id}`, { token: player.token }),
  };
}

async function wantItem(id, state, quantity) {
  const row = await itemRow(id);
  assert.deepEqual([row.vault_state, row.quantity], [state, quantity]);
}

for (const game of games) {
  describe(`conformance: ${game.id}`, () => {
    const second = { nativeItemId: game.tool ?? game.other, quantity: 1 };
    before(async () => {
      await game.seed?.();
    });

    test("CON-1: preview writes nothing and refuses before removal", async () => {
      const a = await link(game, { slots: 1 });
      const { status, body } = await a.preview(second, { nativeItemId: "nothing:here", quantity: 1 }, { nativeItemId: game.stack, quantity: 5 });
      assert.equal(status, 200);
      assert.deepEqual(body.results.map((r) => [r.index, r.accepted]), [[0, true], [1, false], [2, false]]);
      assert.ok(body.results.slice(1).every((r) => r.reason));
      assert.deepEqual(await itemsOf(a.player), []);
    });

    test("CON-1: import can still refuse after preview", async () => {
      const a = await link(game, { slots: 1 });
      assert.equal((await a.preview(second)).body.results[0].accepted, true);
      await a.importStack(); // the vault fills after the preview
      const { status, body } = await a.importItems(second);
      assert.equal(status, 200);
      assert.deepEqual(body.imported, []);
      assert.equal(body.rejected.length, 1);
      assert.equal(body.rejected[0].nativeItemId, second.nativeItemId);
      assert.ok(body.rejected[0].reason);
    });

    test("CON-2: only one client can claim", async () => {
      const a = await link(game);
      const { id } = (await a.checkout(await a.importStack())).body;
      const first = await a.claim(id);
      assert.deepEqual([first.status, first.body.claimed], [200, true]);
      assert.equal((await a.claim(id, "claim-2")).status, 409);
      assert.equal((await a.claim("no-such-session")).status, 404);
    });

    for (const [name, report, state, quantity] of [
      ["CON-3: quantity 0 consumes the item", { quantity: 0 }, "Consumed", 0],
      ["CON-3: an item left out returns in full", undefined, "Stored", 5],
      ["CON-3: an item with no quantity returns in full", {}, "Stored", 5],
      ["CON-4: an unconfirmed item is locked", { quantity: 0, unconfirmed: true }, "Locked", 5],
      ["CON-5: what did not fit stays in the vault", { quantity: 2 }, "Stored", 2],
    ]) {
      test(name, async () => {
        const a = await link(game);
        const itemId = await a.importStack();
        const id = await a.claimed(itemId);
        assert.equal((await a.reconcile(id, report ? [{ itemId, ...report }] : [])).status, 200);
        await wantItem(itemId, state, quantity);
      });
    }

    // The silence timeouts themselves are in checkout-sweep.test.mjs.
    test("CON-6: no heartbeat after close", async () => {
      const a = await link(game);
      const itemId = await a.importStack();
      const id = await a.claimed(itemId);
      const beat = () => a.post(`/api/sessions/${id}/heartbeat`, { items: [{ itemId, quantity: 5 }] });
      assert.equal((await beat()).status, 200);
      assert.equal((await a.reconcile(id)).status, 200);
      assert.equal((await beat()).status, 404);
    });

    test("CON-7: what reconcile answers", async () => {
      const a = await link(game);
      const itemId = await a.importStack();
      const id = await a.claimed(itemId);
      // 409: another client holds the claim. 400: the report is wrong.
      assert.equal((await a.reconcile(id, [], "claim-2")).status, 409);
      assert.equal((await a.reconcile(id, [{ itemId: "not-in-session" }])).status, 400);
      await wantItem(itemId, "CheckedOut", 5);
      // 200, and a repeat is safe even if it says something else.
      assert.equal((await a.reconcile(id, [{ itemId, quantity: 2 }])).status, 200);
      assert.equal((await a.reconcile(id, [{ itemId, quantity: 0 }])).status, 200);
      await wantItem(itemId, "Stored", 2);
      assert.equal((await a.reconcile("no-such-session")).status, 404);

      const abandoned = await a.claimed(itemId);
      await sql(["UPDATE checkout_sessions SET status = 'Abandoned' WHERE id = ?", abandoned]);
      const late = await a.reconcile(abandoned);
      assert.equal(late.status, 409);
      assert.match(late.body.error, /abandoned/);
      assert.equal((await a.read(abandoned)).body.status, "Abandoned");
    });

    test("CON-9: a checked-out item cannot be used twice", async () => {
      const a = await link(game);
      const itemId = await a.importStack();
      const other = await a.importOne(second);
      assert.equal((await a.checkout(itemId)).status, 200);
      assert.equal((await a.checkout(itemId)).status, 400);
      assert.equal((await a.checkout(other)).status, 409);
      const sale = await a.post(`/api/shop/${game.id}/sell`, { subcategory: game.sellAs, quantity: 1 });
      assert.deepEqual([sale.status, sale.body], [400, "insufficient quantity in vault"]);
      await wantItem(itemId, "CheckedOut", 5);
    });

    test("CON-11, CON-12: an item comes back as it was, twice", { skip: !game.tool && "no tools to wear or enchant" }, async () => {
      const a = await link(game);
      const currentDurability = Math.trunc(game.toolMax / 2);
      const itemId = await a.importOne({ ...second, currentDurability, maxDurability: game.toolMax, enchantments: [{ id: game.enchant, level: 3 }] });
      for (let trip = 0; trip < 2; trip++) {
        const id = await a.claimed(itemId);
        const { items } = (await a.read(id)).body;
        assert.equal(items.length, 1);
        assert.equal(items[0].nativeItemId, game.tool);
        assert.equal(items[0].durabilityFraction, currentDurability / game.toolMax);
        assert.deepEqual(items[0].item.tags, [`enchant:${game.enchant}:3`]);
        assert.equal((await a.reconcile(id)).status, 200);
      }
    });

    test("NET-5: an oversized request is refused", async () => {
      const a = await link(game);
      assert.equal((await a.importItems({ nativeItemId: "x".repeat(1 << 20), quantity: 1 })).status, 400);
      assert.deepEqual(await itemsOf(a.player), []);
    });

    test("AUTH-6: a token reaches its own game only, and no account route", async () => {
      const a = await link(game);
      const itemId = await a.importStack();
      const token = await makeToken(a.player.id, `not-${game.id}`);
      const body = { gameId: game.id, itemIds: [itemId], items: [{ ...second }], subcategory: game.sellAs, nativeItemId: game.stack, quantity: 1 };
      for (const path of [
        "/api/sessions",
        "/api/players/me/items/import",
        "/api/players/me/items/import/preview",
        "/api/players/me/items/import/hold",
        `/api/games/${game.id}/eligibility`,
        `/api/shop/${game.id}/buy`,
        `/api/shop/${game.id}/sell`,
        `/api/shop/${game.id}/sell-direct`,
      ]) {
        const refused = await api("POST", path, { token, body });
        assert.deepEqual([refused.status, refused.body], [403, "this link is for another game"], path);
      }
      for (const path of ["link-device", "vault-capacity/purchase", "adapter-tokens/revoke"]) {
        assert.equal((await a.post(`/api/players/me/${path}`, { code: "x" })).status, 401, path);
      }
      await wantItem(itemId, "Stored", 5);
    });
  });
}

// The whole of a mod's use of the vault, linked as a mod links. The rest of
// AUTH-7 (single use, expiry, rate limit) is in link.test.mjs.
test("a mod links, stores, plays, returns and sells", async () => {
  const player = await makePlayer({ game: "none" });
  const session = await makeSession(player.id);
  // Starting a link is limited by address, so this test has one of its own.
  const headers = { "CF-Connecting-IP": `conformance-${randomUUID()}` };
  const { code } = (await api("POST", "/api/adapter/link/start", { headers })).body;
  assert.equal((await api("POST", "/api/players/me/link-device", { session, body: { code } })).status, 200);
  const { token } = (await api("POST", "/api/adapter/link/poll", { body: { code } })).body;

  const post = async (path, body) => {
    const answer = await api("POST", path, { token, body });
    assert.equal(answer.status, 200, `${path}: ${JSON.stringify(answer.body)}`);
    return answer.body;
  };
  const items = [{ nativeItemId: "minecraft:diamond_sword", quantity: 1, currentDurability: 1561, maxDurability: 1561 }, { nativeItemId: "minecraft:coal", quantity: 20 }];
  const [sword] = (await post("/api/players/me/items/import", { gameId: "minecraft", items })).imported;
  const { id } = await post("/api/sessions", { gameId: "minecraft", itemIds: [sword.id] });
  await post(`/api/sessions/${id}/claim`, { claimId: "c" });
  assert.equal((await api("GET", `/api/sessions/${id}`, { token })).body.items[0].nativeItemId, "minecraft:diamond_sword");
  await post(`/api/sessions/${id}/heartbeat`, { claimId: "c", items: [{ itemId: sword.id, durability: 0.9 }] });
  await post(`/api/sessions/${id}/reconcile`, { claimId: "c", items: [{ itemId: sword.id, durability: 0.85, quantity: 1 }] });
  await wantItem(sword.id, "Stored", 1);
  assert.equal(JSON.parse((await itemRow(sword.id)).stats_json).durability, 0.85);
  assert.deepEqual(await post("/api/shop/minecraft/sell", { subcategory: "Coal", quantity: 20 }), { balance: 700 });
});
