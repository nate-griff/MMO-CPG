// The real sweeper, on its real 60 second timer. Takes about a minute.
import assert from "node:assert/strict";
import { test } from "node:test";
import * as h from "./harness.mjs";

test("the sweeper locks, returns and leaves alone the right sessions", { timeout: 150_000 }, async () => {
  const silent = await h.session(1);
  const claimedSilent = await h.session(1);
  const neverRecent = await h.session(1);
  const neverOld = await h.session(1);
  const alive = await h.session(1);
  await h.post(claimedSilent, "claim", { claimId: "c" });
  await h.post(alive, "heartbeat", { items: [] });
  const age = (column, minutes, s) => [
    `UPDATE checkout_sessions SET ${column} = datetime('now', '-${minutes} minutes') WHERE id = ?`,
    s.id,
  ];
  await h.sql(
    age("last_heartbeat_at", 10, silent),
    age("last_heartbeat_at", 10, claimedSilent),
    age("started_at", 10, neverRecent),
    age("started_at", 120, neverOld),
  );

  const deadline = Date.now() + 130_000;
  while ((await h.sessionRow(silent.id)).status === "Active") {
    assert.ok(Date.now() < deadline, "the sweeper never ran");
    await new Promise((r) => setTimeout(r, 2000));
  }
  await new Promise((r) => setTimeout(r, 1000));

  const status = async (s) => [(await h.sessionRow(s.id)).status, ...(await h.states(...s.items))];
  assert.deepEqual(await status(silent), ["Abandoned", "Locked"]);
  assert.deepEqual(await status(claimedSilent), ["Abandoned", "Locked"]);
  assert.deepEqual(await status(neverOld), ["Abandoned", "Stored"]);
  assert.deepEqual(await status(neverRecent), ["Active", "CheckedOut"]);
  assert.deepEqual(await status(alive), ["Active", "CheckedOut"]);
});
