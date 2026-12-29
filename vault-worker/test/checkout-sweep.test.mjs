// Abandoned checkouts: the sweeper on its real 60 second timer (about a minute),
// then the Worker's alarm run by hand.
import assert from "node:assert/strict";
import { describe, test } from "node:test";
import * as c from "./checkout-helpers.mjs";
import * as harness from "./harness.mjs";

const h = { ...harness, ...c };
const outcome = async (s) => [(await h.sessionRow(s.id)).status, ...(await h.states(...s.items))];

test("the timer locks, returns and leaves alone the right sessions", { timeout: 150_000 }, async () => {
  const silent = await h.session(2);
  const claimed = await h.session(1);
  const neverRecent = await h.session(1);
  const neverOld = await h.session(1);
  const alive = await h.session(1);
  await h.post(claimed, "claim", { claimId: "c" });
  await h.post(alive, "heartbeat", {});
  // An item some other path already returned stays as it is.
  await h.sql(["UPDATE canonical_items SET vault_state = 'Stored' WHERE id = ?", silent.items[1]]);
  await h.age(claimed, "last_heartbeat_at", 10);
  await h.age(neverRecent, "started_at", 10);
  await h.age(neverOld, "started_at", 120);
  await h.age(alive, "started_at", 120);
  await h.age(silent, "last_heartbeat_at", 10);

  const deadline = Date.now() + 130_000;
  while ((await h.sessionRow(silent.id)).status === "Active") {
    assert.ok(Date.now() < deadline, "the sweeper never ran");
    await new Promise((r) => setTimeout(r, 1000));
  }
  await new Promise((r) => setTimeout(r, 500));

  assert.deepEqual(await outcome(silent), ["Abandoned", "Locked", "Stored"]);
  assert.deepEqual(await outcome(claimed), ["Abandoned", "Locked"]);
  assert.deepEqual(await outcome(neverOld), ["Abandoned", "Stored"]);
  assert.deepEqual(await outcome(neverRecent), ["Active", "CheckedOut"]);
  assert.deepEqual(await outcome(alive), ["Active", "CheckedOut"]);
  assert.equal((await h.itemRow(silent.items[0])).checked_out_to_session_id, silent.id);
  assert.equal((await h.itemRow(neverOld.items[0])).checked_out_to_session_id, null);
  assert.equal((await h.post(claimed, "reconcile", { claimId: "c" })).status, 200, "a late report still counts");
  assert.deepEqual(await outcome(claimed), ["Reconciled", "Stored"]);
});

describe("alarm", { skip: h.isGo && "the Go vault has no alarm to run" }, () => {
  /** Runs the alarm as if the last sweep was this many minutes ago. */
  async function sweepAfter(minutes, { keepGrace = false } = {}) {
    if (!keepGrace) await h.sql(["DELETE FROM meta WHERE key = 'sweep_grace'"]);
    await h.sql([
      "INSERT INTO meta (key, value) VALUES ('last_sweep_at', ?) ON CONFLICT (key) DO UPDATE SET value = excluded.value",
      String(Date.now() - minutes * 60_000),
    ]);
    await h.runAlarm();
  }
  const quiet = async (minutes) => {
    const s = await h.session(1);
    await h.age(s, "last_heartbeat_at", minutes);
    return s;
  };

  test("on time, five silent minutes lock", async () => {
    const [stale, fresh] = [await quiet(6), await quiet(4)];
    await sweepAfter(1);
    assert.deepEqual(await outcome(stale), ["Abandoned", "Locked"]);
    assert.deepEqual(await outcome(fresh), ["Active", "CheckedOut"]);
  });

  test("after an outage, silence during it does not lock until five more minutes", async () => {
    const live = await quiet(31);
    const dead = await quiet(36);
    const neverOld = await h.session(1);
    await h.age(neverOld, "started_at", 61);
    await sweepAfter(30);
    assert.deepEqual(await outcome(live), ["Active", "CheckedOut"]);
    assert.deepEqual(await outcome(dead), ["Abandoned", "Locked"], "silent before the outage already");
    assert.deepEqual(await outcome(neverOld), ["Abandoned", "Stored"], "the hour is by the plain clock");
    await sweepAfter(1, { keepGrace: true });
    assert.deepEqual(await outcome(live), ["Active", "CheckedOut"]);
    // A second outage before the first one's grace is over.
    await sweepAfter(3, { keepGrace: true });
    assert.deepEqual(await outcome(live), ["Active", "CheckedOut"]);
    const { value } = await h.one("SELECT value FROM meta WHERE key = 'sweep_grace'");
    await h.sql(["UPDATE meta SET value = ? WHERE key = 'sweep_grace'", JSON.stringify({ ...JSON.parse(value), until: Date.now() - 1 })]);
    await sweepAfter(1, { keepGrace: true });
    assert.deepEqual(await outcome(live), ["Abandoned", "Locked"]);
  });

  test("one unreadable session does not stop the others", async () => {
    const broken = await quiet(10);
    await h.sql(["UPDATE checkout_sessions SET item_ids_json = 'broken' WHERE id = ?", broken.id]);
    const stale = await quiet(10);
    await sweepAfter(1);
    assert.deepEqual(await outcome(broken), ["Active", "CheckedOut"]);
    assert.deepEqual(await outcome(stale), ["Abandoned", "Locked"]);
    await h.sql(["UPDATE checkout_sessions SET item_ids_json = '[]' WHERE id = ?", broken.id]);
  });

  test("a sweep and a report at once settle each item once", async () => {
    for (let round = 0; round < 10; round++) {
      const s = await h.session(1);
      await h.post(s, "claim", { claimId: "c" });
      await h.age(s, "last_heartbeat_at", 10);
      const [, report] = await Promise.all([sweepAfter(1), h.post(s, "reconcile", { claimId: "c" })]);
      assert.equal(report.status, 200);
      assert.deepEqual(await outcome(s), ["Reconciled", "Stored"]);
    }
  });
});
