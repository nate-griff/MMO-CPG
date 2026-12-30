// The migrations and the data they seed, on SQLite in memory with no vault
// running. The last test checks that the vault under test holds the same data.
import assert from "node:assert/strict";
import { createHash } from "node:crypto";
import { readFileSync } from "node:fs";
import { DatabaseSync } from "node:sqlite";
import { test } from "node:test";
import "../scripts/gen-schema.mjs";
import { sql } from "./harness.mjs";

const { migrations } = await import("../src/schema.gen.ts");

/** A database, and a way to bring it up to a migration number. */
function open() {
  const db = new DatabaseSync(":memory:");
  let version = 0;
  return {
    upTo(target = Infinity) {
      for (const migration of migrations) {
        if (migration.version <= version || migration.version > target) continue;
        db.exec(`BEGIN; ${migration.up}; COMMIT`);
        version = migration.version;
      }
      return this;
    },
    exec: (query) => db.exec(query),
    all: (query, ...params) => db.prepare(query).all(...params).map((row) => ({ ...row })),
    one: (query, ...params) => ({ ...db.prepare(query).get(...params) }),
    price(game, subcategory) {
      const row = db.prepare("SELECT sell_price, buy_price FROM shop_listings WHERE game_id = ? AND subcategory = ?").get(game, subcategory);
      return row && [row.sell_price, row.buy_price];
    },
  };
}

const tierOf = (sell) => Math.min(Math.max(Math.floor(2 * Math.log(sell)), 1), 10);

// A vault runs each migration once and remembers only its number, so a change to
// one in a release never reaches a vault that already ran it. Add a line for each
// new migration, and change a line only until that migration is released.
const checksums = {
  "00001_initial_schema.sql": "22e054e821cbd557407723e1832680dc39372999ddc72ae9b72f9272f7393478",
  "00002_phase05_economy.sql": "32f33cc6189d98a809d657f5a8d24d14cafa6ae1cfc5f2e639a2d7e07d565727",
  "00003_phase1_minecraft.sql": "0465f839decb0438284725f46b77b8149f8e54060e1a87016e25fb7cb6bca91e",
  "00004_one_active_session_per_player_game.sql": "75bc9acd86d10e0950dc4fee6c180aabfb25a66fb1e88d03c4565ff01733f053",
  "00005_shop_price_guards_and_economy_expansion.sql": "c51303792dddb17c97e2040d5b082e1edaf9ed069676f9790016e75d99a6f969",
  "00006_reprice_original_seed_items.sql": "a49b79491f6d4319a7b4688b6949c58d10a1d43412f82694812290d2613f94d9",
  "00007_session_claim.sql": "505f739d6720cd8fcfcab3f5461e8073c9286a423e2f81bca9e2767707fae5e1",
  "00008_close_firework_coin_loop.sql": "158e07688acd9ed27969058a1cc8dc02a9377f83d56396481a77ae26a48dccf2",
  "00009_request_keys.sql": "7b4c0795b3b9d4503533ea825291d4d3a0bee39c2667829d456728511e8198d1",
  "00010_game_scoped_tokens.sql": "47be770ff332ef66dd6325a5f1e3208585850e5ac3c5bb9ef619d95d06e0a315",
  "00011_vouched_by.sql": "fab3577bc634157258abc2d72c57da53dbd80ef90cc669a09886fc5bd7d4c673",
  "00012_game_servers.sql": "1e0afe4ff3accbc4276b1e1e4089156a281d55e55ea532ecb35f7f83ab482501",
  "00013_stardew_crops.sql": "40f4f91023ec08a31a909025036f341bffd1bc99344e0a841426135be38d41b1",
  "00014_crop_prices_by_grow_time.sql": "9a5191ea8a890b1ba30567e150469bd7fcd0c67084b001bdf324d3ed44331fc6",
  "00015_unblocked_mods.sql": "00464f9a5f72c1b51779c903a573366955cd150506b39fa003720f3d4bd55eef",
  "00016_worker_tables.sql": "8f93dd737371d5d939ea2c483ae14680aa9564bd59c3cd77c327f58ee1759238",
  "00017_admin_log.sql": "a83333be92ec2b5c8f01034f09f3d7f5697a43e63cfd1365866f0486be55090c",
  "00018_shared_item_list.sql": "67142a74ede9494eed32c1fe8bf9b57b47e2984d19f45d779512ae66189323ba",
  "00019_moderation.sql": "39af6e5aba825621639b5f6abe78252113f4c6c367592c7348042aa95a5284a6",
  "00020_villager_loop_prices.sql": "26055d5ba59d27528c5194080febfb362ca74f96d786e87299f3f0bc3003ce6e",
  "00021_sell_limits.sql": "6c7f46939f7aa4d41b22d309226652e216affebe4115af4b1f184a869c4b0902",
  "00022_stardew_shop.sql": "0853695feec21641782b543b461c8273e613a7c637f3e98ca8392f9f92e292d4",
  "00023_sign_in.sql": "15d44ad9ed193b693cb4c770a3a01c17ca0debf417b230464e2c35cb45072aeb",
};

test("no migration has changed, and none is missing here", () => {
  assert.deepEqual(Object.fromEntries(migrations.map((m) => [m.name, createHash("sha256").update(m.up).digest("hex")])), checksums);
  assert.deepEqual(migrations.map((m) => m.version), migrations.map((_, i) => i + 1));
});

// --- Seeded data

test("the Minecraft catalog has every item, and accepts its categories", () => {
  const db = open().upTo();
  assert.deepEqual(db.all("SELECT category, COUNT(*) AS n FROM game_item_mappings WHERE game_id = 'minecraft' GROUP BY category ORDER BY category"), [
    { category: "Armor", n: 20 },
    { category: "BuildingBlock", n: 1 },
    { category: "Material", n: 160 },
    { category: "Tool", n: 24 },
    { category: "Weapon", n: 6 },
  ]);
  assert.deepEqual(
    db.all("SELECT category, allowed FROM import_rules WHERE game_id = 'minecraft' ORDER BY category").map((r) => [r.category, r.allowed]),
    [["Armor", 1], ["BuildingBlock", 1], ["Material", 1], ["Tool", 1], ["Weapon", 1]],
  );
  assert.equal(db.one("SELECT base_tier FROM game_item_mappings WHERE native_item_id = 'minecraft:diamond_sword'").base_tier, 7);
});

test("Minecraft prices are those in docs/economy/initial-economy-table.csv, and tiers follow them", () => {
  const db = open().upTo();
  const [head, ...lines] = readFileSync(new URL("../../docs/economy/initial-economy-table.csv", import.meta.url), "utf8")
    .trim()
    .split(/\r?\n/)
    .map((line) => line.split(",").map((cell) => cell.trim()));
  const [name, sell, buy] = ["item_name", "sell_price", "buy_price"].map((column) => head.indexOf(column));
  const table = new Map(lines.map((line) => [line[name], [Number(line[sell]), Number(line[buy])]]));
  // Migration 14 raised what these cost, to match Stardew Valley's.
  const crops = { Wheat: 62, Carrot: 30, Potato: 32, Beetroot: 22 };
  // Migration 20 lowered what these sell for, to close villager trades.
  const lowered = {
    Emerald: 25,
    EmeraldBlock: 225,
    LapisLazuli: 30,
    LapisBlock: 270,
    Glowstone: 123,
    GlowstoneDust: 30,
    EnderPearl: 154,
    EnderEye: 224,
    ExperienceBottle: 92,
    QuartzBlock: 30,
    GoldenCarrot: 30,
    PumpkinPie: 7,
    Apple: 7,
    Bread: 5,
    CookedPorkchop: 6,
    CookedChicken: 3,
    Arrow: 1,
    Charcoal: 30,
  };
  const listings = db.all(
    `SELECT l.subcategory, l.sell_price, l.buy_price, m.base_tier FROM shop_listings l
     JOIN game_item_mappings m ON m.game_id = l.game_id AND m.category = l.category AND m.subcategory = l.subcategory
     WHERE l.game_id = 'minecraft'`,
  );
  assert.equal(listings.length, 161);
  for (const { subcategory, sell_price, buy_price, base_tier } of listings) {
    const [tableSell, wantBuy] = table.get(subcategory.toLowerCase()) ?? [];
    const wantSell = lowered[subcategory] ?? tableSell;
    assert.deepEqual([sell_price, buy_price, base_tier], [wantSell, crops[subcategory] ?? wantBuy, tierOf(wantSell)], subcategory);
  }
});

test("every seeded listing names an item of its game, and its import rule accepts it", () => {
  const lost = open().upTo().all(
    `SELECT l.game_id, l.subcategory FROM shop_listings l
     LEFT JOIN game_item_mappings m ON m.game_id = l.game_id AND m.category = l.category AND m.subcategory = l.subcategory
     LEFT JOIN import_rules r ON r.game_id = l.game_id AND r.category = l.category AND r.allowed = 1
     WHERE m.id IS NULL OR r.id IS NULL`,
  );
  assert.deepEqual(lost, []);
});

test("Stardew Valley's goods are mapped one to one, listed, and all Material", () => {
  const db = open().upTo();
  const crops = {
    "(O)24": "Parsnip", "(O)190": "Cauliflower", "(O)192": "Potato", "(O)284": "Beetroot", "(O)Carrot": "Carrot", "(O)262": "Wheat", "(O)276": "Pumpkin",
  };
  const rows = db.all("SELECT native_item_id, category, subcategory, material FROM game_item_mappings WHERE game_id = 'stardew'");
  const named = Object.fromEntries(rows.map((r) => [r.native_item_id, r.subcategory]));
  for (const [id, name] of Object.entries(crops)) assert.equal(named[id], name);
  assert.equal(rows.length, 222);
  assert.ok(rows.every((r) => r.category === "Material" && !r.material && /^\(O\)\w+$/.test(r.native_item_id)));
  assert.deepEqual(
    db.all("SELECT subcategory FROM shop_listings WHERE game_id = 'stardew'").map((r) => r.subcategory).sort(),
    rows.map((r) => r.subcategory).sort(),
  );
  assert.deepEqual(db.all("SELECT category, allowed FROM import_rules WHERE game_id = 'stardew'"), [{ category: "Material", allowed: 1 }]);
});

// The game sells these for its own gold on a set schedule, or they are made
// straight from what it sells, so buying them back would turn gold into coins.
// Sandy sells cactus fruit and coconuts, and Krobus void eggs. Seeds are only to
// plant.
test("goods Stardew sells for gold, seeds and saplings are not bought back", () => {
  const db = open().upTo();
  for (const name of ["Wood", "Stone", "Coal", "CopperOre", "IronOre", "GoldOre", "CopperIngot", "IronIngot", "GoldIngot", "CactusFruit", "Coconut", "VoidEgg"]) {
    assert.equal(db.price("stardew", name)[0], 0, name);
  }
  const unsold = db.all("SELECT subcategory FROM shop_listings WHERE game_id = 'stardew' AND sell_price = 0").map((r) => r.subcategory);
  const planting = unsold.filter((name) => /(Seeds|Sapling|Starter|Shoot|Tuber)$/.test(name));
  assert.equal(planting.length, 43);
  assert.equal(unsold.length, 43 + 12);
});

// --- The shared item list

test("every seeded catalog row and price is a name in the shared list, and a name has one category", () => {
  const db = open().upTo();
  assert.deepEqual(
    db.all(`SELECT game_id, subcategory FROM shop_listings l WHERE NOT EXISTS
      (SELECT 1 FROM item_types t WHERE t.category = l.category AND t.subcategory = l.subcategory)`),
    [],
  );
  assert.deepEqual(db.all("SELECT subcategory FROM item_types GROUP BY lower(subcategory) HAVING COUNT(DISTINCT category) > 1"), []);
  // Crops are the names two games share.
  assert.equal(db.one("SELECT COUNT(*) AS n FROM item_types WHERE subcategory = 'Potato'").n, 1);
});

test("the database refuses a catalog row whose name is not in the shared list", () => {
  const db = open().upTo();
  assert.throws(
    () => db.exec("INSERT INTO game_item_mappings (id, game_id, native_item_id, category, subcategory, base_tier) VALUES ('x', 'g', 'n', 'Material', 'Nothing', 1)"),
    /FOREIGN KEY constraint failed/,
  );
});

// --- Prices

test("nothing can be bought in one game and sold in another at a profit", () => {
  const loops = open().upTo().all(
    `SELECT subcategory, MIN(buy_price) AS buy, MAX(sell_price) AS sell FROM shop_listings
     GROUP BY subcategory HAVING MIN(buy_price) <= MAX(sell_price)`,
  );
  assert.deepEqual(loops, []);
});

test("a name two games list costs the same to buy in both", () => {
  const differs = open().upTo().all(
    `SELECT subcategory FROM shop_listings WHERE game_id IN ('minecraft', 'stardew')
     GROUP BY subcategory HAVING MIN(buy_price) != MAX(buy_price)`,
  );
  assert.deepEqual(differs, []);
});

// Every recipe in the game that turns listed goods into another listed good the
// shop buys back. Coal counts as free: players get it for gold or wood, so it
// costs them no coins. Crops and gems copied over time are not here.
test("smelting and crafting bought Stardew goods makes no coins", () => {
  const db = open().upTo();
  const recipes = [
    [{ CopperOre: 5, Coal: 1 }, "CopperIngot", 1],
    [{ IronOre: 5, Coal: 1 }, "IronIngot", 1],
    [{ GoldOre: 5, Coal: 1 }, "GoldIngot", 1],
    [{ IridiumOre: 5, Coal: 1 }, "IridiumBar", 1],
    [{ Quartz: 1, Coal: 1 }, "RefinedQuartz", 1],
    [{ FireQuartz: 1, Coal: 1 }, "RefinedQuartz", 3],
    // The heavy furnace can give up to four for one.
    [{ FireQuartz: 5, Coal: 3 }, "RefinedQuartz", 20],
    [{ Wood: 10 }, "Coal", 1],
    [{ CopperIngot: 3 }, "IronIngot", 1],
    [{ IronIngot: 2 }, "GoldIngot", 1],
  ];
  for (const [parts, made, count] of recipes) {
    const cost = Object.entries(parts).reduce((sum, [name, n]) => sum + (name === "Coal" ? 0 : db.price("stardew", name)[1] * n), 0);
    assert.ok(db.price("stardew", made)[0] * count <= cost, made);
  }
});

test("crafting firework rockets from bought parts makes no coins", () => {
  const db = open().upTo();
  const cost = db.price("minecraft", "Paper")[1] + db.price("minecraft", "Gunpowder")[1];
  assert.ok(3 * db.price("minecraft", "FireworkRocket")[0] <= cost);
});

// The method in docs/economy/crop-pricing.md. Add a new crop here.
test("crop prices follow grow time", () => {
  const db = open().upTo();
  const fieldHours = 23.89 / 60; // wheat, carrot, potato
  const beetrootHours = 15.36 / 60;
  const stardewDayHours = 860 / 3600;
  // Coins per tile per hour of Minecraft's own field crops. Carrot and potato
  // drop 26/7 on average, and one of them is replanted.
  const rate = (subcategory, netYield, hours) => (db.price("minecraft", subcategory)[0] * netYield) / hours;
  const wheat = rate("Wheat", 1, fieldHours);
  const carrot = rate("Carrot", 26 / 7 - 1, fieldHours);
  const potato = rate("Potato", 26 / 7 - 1, fieldHours);
  const beetroot = rate("Beetroot", 1, beetrootHours);
  const reference = (wheat + carrot + potato + beetroot) / 4;

  const crops = [
    // subcategory, days, crops per harvest, coins per hour
    ["Parsnip", 4, 1, reference],
    ["Cauliflower", 12, 1, reference],
    ["Potato", 6, 1.25, potato],
    ["Beetroot", 6, 1, beetroot],
    ["Carrot", 3, 1, carrot],
    ["Wheat", 4, 1, wheat],
    ["Pumpkin", 13, 1, reference],
    // A crop that regrows: the days to its last harvest in the seasons it grows
    // in, and everything picked by then.
    ["GreenBean", 25, 6, reference],
    ["Garlic", 4, 1, reference],
    ["Kale", 6, 1, reference],
    ["UnmilledRice", 8, 1, reference],
    ["CoffeeBean", 54, 92, reference],
    ["Tomato", 27, 5, reference],
    ["Radish", 6, 1, reference],
    ["RedCabbage", 9, 1, reference],
    ["Hops", 27, 17, reference],
    ["Corn", 54, 11, reference],
    ["SummerSquash", 27, 8, reference],
    ["TaroRoot", 10, 1, reference],
    ["Eggplant", 25, 5, reference],
    ["Artichoke", 8, 1, reference],
    ["Amaranth", 7, 1, reference],
    ["BokChoy", 4, 1, reference],
    ["Yam", 10, 1, reference],
    ["Broccoli", 24, 5, reference],
    ["Rhubarb", 13, 1, reference],
    ["Strawberry", 24, 5, reference],
    ["Melon", 12, 1, reference],
    ["Blueberry", 25, 12, reference],
    ["HotPepper", 26, 8, reference],
    ["Starfruit", 13, 1, reference],
    ["Cranberries", 27, 10, reference],
    ["Grape", 25, 6, reference],
    ["Powdermelon", 7, 1, reference],
    ["AncientFruit", 77, 8, reference],
    ["Pineapple", 21, 2, reference],
  ];
  for (const [subcategory, days, perHarvest, coins] of crops) {
    const minecraft = db.price("minecraft", subcategory);
    // Never below what Minecraft pays for the same crop.
    const sell = Math.max(Math.round((coins * days * stardewDayHours) / perHarvest), minecraft?.[0] ?? 0);
    const buy = sell * (sell >= 100 ? 3 : 2);
    assert.deepEqual(db.price("stardew", subcategory), [sell, buy], `stardew ${subcategory}`);
    if (minecraft) assert.equal(minecraft[1], buy, `minecraft ${subcategory}`);
    const { base_tier } = db.one("SELECT base_tier FROM game_item_mappings WHERE game_id = 'stardew' AND subcategory = ?", subcategory);
    assert.equal(base_tier, tierOf(sell), `stardew ${subcategory} tier`);
  }
});

test("a vault gets selling limits, and no price it pays is above the coin limit", () => {
  const limits = (db) => db.one("SELECT sell_items_per_minute, sell_items_per_hour, sell_coins_per_hour FROM economy_config");
  assert.deepEqual(limits(open().upTo()), { sell_items_per_minute: 2000, sell_items_per_hour: 10000, sell_coins_per_hour: 500000 });

  const dear = open().upTo(20);
  dear.exec("UPDATE shop_listings SET sell_price = 900000, buy_price = 900001 WHERE game_id = 'minecraft' AND subcategory = 'Coal'");
  assert.equal(limits(dear.upTo()).sell_coins_per_hour, 900000);
});

test("the database refuses a price below zero, or one to buy at or below the one to sell", () => {
  const db = open().upTo();
  for (const [sell, buy] of [[-1_000_000, -999_999], [-1, 5], [1, -1], [5, 5]]) {
    assert.throws(
      () => db.exec(`INSERT INTO shop_listings (id, game_id, category, subcategory, sell_price, buy_price) VALUES ('x', 'minecraft', 'Material', 'New', ${sell}, ${buy})`),
      /CHECK constraint failed/,
      `${sell}/${buy}`,
    );
  }
});

// --- Migrating a vault that is in use

test("a repricing leaves an administrator's prices alone", () => {
  const db = open().upTo(5);
  assert.deepEqual(db.price("minecraft", "Diamond"), [25, 50]);
  db.exec(`
    UPDATE shop_listings SET sell_price = 999, buy_price = 1999 WHERE game_id = 'minecraft' AND subcategory = 'Diamond';
    UPDATE shop_listings SET sell_price = 4 WHERE game_id = 'minecraft' AND subcategory = 'Coal';
    UPDATE shop_listings SET buy_price = 5 WHERE game_id = 'minecraft' AND subcategory = 'Cobblestone';
    UPDATE game_item_mappings SET base_tier = 4 WHERE native_item_id = 'minecraft:emerald'`);
  db.upTo();
  const tier = (id) => db.one("SELECT base_tier FROM game_item_mappings WHERE native_item_id = ?", id).base_tier;
  // Prices and tier are judged apart, so an untouched tier still moves.
  assert.deepEqual([db.price("minecraft", "Diamond"), tier("minecraft:diamond")], [[999, 1999], 10]);
  assert.deepEqual([db.price("minecraft", "Coal"), tier("minecraft:coal")], [[4, 7], 7]);
  assert.deepEqual([db.price("minecraft", "Cobblestone"), tier("minecraft:cobblestone")], [[1, 5], 2]);
  assert.deepEqual([db.price("minecraft", "Emerald"), tier("minecraft:emerald")], [[25, 660], 4]);
  assert.deepEqual([db.price("minecraft", "IronIngot"), tier("minecraft:iron_ingot")], [[73, 148], 8]);
});

test("a listing an administrator changed keeps its price when villager loops are closed", () => {
  const db = open().upTo(19);
  db.exec("UPDATE shop_listings SET buy_price = 400 WHERE game_id = 'minecraft' AND subcategory = 'PumpkinPie'");
  db.upTo();
  const tier = (id) => db.one("SELECT base_tier FROM game_item_mappings WHERE native_item_id = ?", id).base_tier;
  assert.deepEqual([db.price("minecraft", "PumpkinPie"), tier("minecraft:pumpkin_pie")], [[121, 400], tierOf(121)]);
  assert.deepEqual([db.price("minecraft", "Emerald"), tier("minecraft:emerald")], [[25, 660], tierOf(25)]);
  assert.deepEqual(db.price("minecraft", "EmeraldBlock"), [225, 7288]);
});

test("the crop repricing leaves a crop alone in every game if one listing of it was edited", () => {
  const db = open().upTo(13);
  db.exec(`
    UPDATE shop_listings SET sell_price = 3, buy_price = 9 WHERE game_id = 'minecraft' AND subcategory = 'Potato';
    DELETE FROM shop_listings WHERE game_id = 'stardew' AND subcategory = 'Beetroot';
    UPDATE shop_listings SET buy_price = 7 WHERE game_id = 'stardew' AND subcategory = 'Parsnip'`);
  db.upTo();
  assert.deepEqual(db.price("minecraft", "Potato"), [3, 9]);
  assert.deepEqual(db.price("stardew", "Potato"), [2, 6]);
  assert.deepEqual(db.price("minecraft", "Beetroot"), [2, 6]);
  assert.equal(db.price("stardew", "Beetroot"), undefined);
  assert.deepEqual(db.price("stardew", "Parsnip"), [2, 7]);
  assert.deepEqual(db.price("stardew", "Carrot"), [15, 30]);
  assert.deepEqual(db.price("minecraft", "Carrot"), [3, 30]);
});

test("the wider Stardew shop adds nothing over an administrator's own catalog and prices", () => {
  const db = open().upTo(18);
  db.exec(`
    INSERT INTO item_types (category, subcategory) VALUES ('Material', 'MyFish'), ('BuildingBlock', 'Clay'), ('Material', 'Copper Ore');
    INSERT INTO game_item_mappings (id, game_id, native_item_id, category, subcategory, base_tier)
      VALUES ('mine', 'stardew', '(O)129', 'Material', 'MyFish', 3);
    INSERT INTO shop_listings (id, game_id, category, subcategory, sell_price, buy_price)
      VALUES ('mine', 'stardew', 'Material', 'MyFish', 7, 9);
    UPDATE shop_listings SET sell_price = 20, buy_price = 40 WHERE game_id = 'minecraft' AND subcategory = 'Stone';
    UPDATE shop_listings SET sell_price = 500, buy_price = 900 WHERE game_id = 'minecraft' AND subcategory = 'Salmon'`);
  db.upTo();
  // Its native id, its name's category, its spelling, or another game's price is taken.
  for (const name of ["Anchovy", "Clay", "CopperOre", "Salmon"]) assert.equal(db.price("stardew", name), undefined, name);
  assert.deepEqual(db.price("stardew", "MyFish"), [7, 9]);
  assert.deepEqual(db.price("minecraft", "Salmon"), [500, 900]);
  // Stone is only sold in Stardew, at 12, which is under what Minecraft now pays.
  assert.equal(db.price("stardew", "Stone"), undefined);
  assert.deepEqual(db.price("stardew", "Sardine"), [13, 28]);
  assert.equal(db.one("SELECT COUNT(*) AS n FROM game_item_mappings WHERE game_id = 'stardew' AND subcategory IN ('Anchovy', 'Clay', 'CopperOre', 'Salmon', 'Stone')").n, 0);
});

test("players, sessions, links and coins from before a migration keep working", () => {
  const db = open().upTo(1);
  db.exec("INSERT INTO players (id, discord_id, username) VALUES ('p', 'd', 'u')");
  db.upTo(6);
  assert.deepEqual(db.one("SELECT balance FROM wallets WHERE player_id = 'p'"), { balance: 0 });
  assert.deepEqual(db.one("SELECT slots FROM vault_capacities WHERE player_id = 'p'"), { slots: 25 });
  db.exec("INSERT INTO checkout_sessions (id, player_id, game_id) VALUES ('s', 'p', 'minecraft')");
  db.upTo(9);
  assert.deepEqual(db.one("SELECT status, claim_id FROM checkout_sessions"), { status: "Active", claim_id: null });

  db.exec(`
    INSERT INTO adapter_tokens (token_hash, player_id) VALUES ('old', 'p');
    INSERT INTO device_links (code, expires_at) VALUES ('old', CURRENT_TIMESTAMP)`);
  db.upTo(10);
  assert.equal(db.one("SELECT game_id FROM adapter_tokens").game_id, "minecraft");
  assert.equal(db.one("SELECT game_id FROM device_links").game_id, "minecraft");
  assert.throws(() => db.exec("INSERT INTO adapter_tokens (token_hash, player_id, game_id) VALUES ('none', 'p', '')"), /CHECK constraint failed/);

  // Coins spent are the vault's own record. Everything else counts as a client's.
  db.exec(`INSERT INTO canonical_items (id, owner_id, category, subcategory, tier, origin_game, origin_item_id)
    VALUES ('i', 'p', 'Material', 'Coal', 7, 'minecraft', 'shop:Coal')`);
  const vouched = { shop_buy: "vault", slot_purchase: "vault", shop_sell: "client", shop_sell_direct: "client" };
  for (const reason of Object.keys(vouched)) {
    db.exec(`INSERT INTO wallet_transactions (id, player_id, amount, balance_after, reason) VALUES ('${reason}', 'p', 1, 1, '${reason}')`);
  }
  db.upTo();
  assert.equal(db.one("SELECT vouched_by FROM canonical_items").vouched_by, "client");
  assert.deepEqual(Object.fromEntries(db.all("SELECT reason, vouched_by FROM wallet_transactions").map((r) => [r.reason, r.vouched_by])), vouched);
  assert.throws(() => db.exec("UPDATE canonical_items SET vouched_by = ''"), /CHECK constraint failed/);
});

test("a vault in use keeps its catalog, prices and items, and their names fill the shared list", () => {
  const db = open().upTo(17);
  db.exec(`
    INSERT INTO players (id, discord_id, username) VALUES ('p', 'd', 'u');
    INSERT INTO game_item_mappings (id, game_id, native_item_id, category, subcategory, base_tier, material, element, max_durability)
      VALUES ('own', 'mygame', 'my:blade', 'Weapon', 'Blade', 4, 'Steel', 'Fire', 100), ('bare', 'mygame', 'my:dust', 'Material', 'Dust', 2, NULL, NULL, NULL),
             ('empty', 'mygame', 'my:ash', 'Material', 'Ash', 2, '', NULL, NULL);
    INSERT INTO shop_listings (id, game_id, category, subcategory, sell_price, buy_price) VALUES ('l', 'mygame', 'Material', 'Unmapped', 1, 2);
    INSERT INTO canonical_items (id, owner_id, category, subcategory, tier, material, origin_game, origin_item_id, tags_json)
      VALUES ('gone', 'p', 'Weapon', 'Bow', 5, 'Yew', 'mygame', 'my:bow', '["enchant:my:true:2"]')`);
  const catalog = () =>
    db.all(`SELECT id, game_id, native_item_id, category, subcategory, base_tier, COALESCE(material, '') AS material, element, max_durability
      FROM game_item_mappings ORDER BY id`);
  const items = () => db.all("SELECT * FROM canonical_items");
  const [rows, held] = [catalog(), items()];
  // Up to the shared list itself. Later migrations add goods of their own.
  db.upTo(18);
  assert.deepEqual(catalog(), rows);
  assert.deepEqual(items(), held);
  assert.deepEqual(
    db.all("SELECT category, subcategory, material FROM item_types WHERE subcategory IN ('Ash', 'Blade', 'Bow', 'Dust', 'Unmapped') ORDER BY subcategory"),
    [
      { category: "Material", subcategory: "Ash", material: "" },
      { category: "Weapon", subcategory: "Blade", material: "Steel" },
      { category: "Weapon", subcategory: "Bow", material: "Yew" },
      { category: "Material", subcategory: "Dust", material: "" },
      { category: "Material", subcategory: "Unmapped", material: "" },
    ],
  );
});

// --- The vault under test

test("the running vault holds the same seeded data", async () => {
  const db = open().upTo();
  for (const query of [
    `SELECT game_id, native_item_id, category, subcategory, base_tier, material, element, max_durability FROM game_item_mappings
     WHERE game_id IN ('minecraft', 'stardew') ORDER BY game_id, native_item_id`,
    `SELECT game_id, category, subcategory, sell_price, buy_price FROM shop_listings
     WHERE game_id IN ('minecraft', 'stardew') ORDER BY game_id, subcategory`,
    `SELECT game_id, category, allowed, max_tier, subcategory_allowlist_json, subcategory_denylist_json FROM import_rules
     WHERE game_id IN ('minecraft', 'stardew') ORDER BY game_id, category`,
    "SELECT starting_slots, slots_per_band, band_base_cost, band_growth_percent, max_slots FROM economy_config",
  ]) {
    assert.deepEqual((await sql([query]))[0], db.all(query));
  }
});
