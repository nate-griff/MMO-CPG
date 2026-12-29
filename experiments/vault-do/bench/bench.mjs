// Full checkout lifecycles against a running vault (TARGET, BASE_URL as in the tests).
// Each virtual player repeats: checkout, get, claim, 3 heartbeats, reconcile.
import * as h from "../test/harness.mjs";

const seconds = Number(process.env.BENCH_SECONDS ?? 15);
const levels = (process.env.BENCH_LEVELS ?? "1,16,64").split(",").map(Number);
const percentile = (sorted, p) => sorted[Math.min(sorted.length - 1, Math.floor((p / 100) * sorted.length))] ?? 0;

for (const concurrency of levels) {
  const players = [];
  for (let i = 0; i < concurrency; i++) {
    const player = await h.makePlayer();
    player.items = [await h.makeItem(player), await h.makeItem(player)];
    players.push(player);
  }
  const times = {};
  const rows = {};
  let requests = 0;
  let errors = 0;
  const timed = async (name, call) => {
    const start = performance.now();
    const res = await call();
    (times[name] ??= []).push(performance.now() - start);
    requests++;
    if (res.status !== 200) errors++;
    const written = res.headers.get("x-rows-written");
    if (written !== null) rows[name] = { read: Number(res.headers.get("x-rows-read")), written: Number(written) };
    return res;
  };
  const end = performance.now() + seconds * 1000;
  const started = performance.now();
  await Promise.all(
    players.map(async (player) => {
      while (performance.now() < end) {
        const created = await timed("checkout", () => h.checkout(player, player.items));
        const s = { id: created.body.id, player };
        const heartbeat = { claimId: "bench", items: [{ itemId: player.items[0], durability: 0.5 }] };
        await timed("get", () => h.api("GET", `/api/sessions/${s.id}`, { token: player.token }));
        await timed("claim", () => h.post(s, "claim", { claimId: "bench" }));
        for (let i = 0; i < 3; i++) await timed("heartbeat", () => h.post(s, "heartbeat", heartbeat));
        await timed("reconcile", () => h.post(s, "reconcile", { claimId: "bench", items: [] }));
      }
    }),
  );
  const elapsed = (performance.now() - started) / 1000;
  console.log(`\n${h.target}: ${concurrency} players at once, ${(requests / elapsed).toFixed(0)} requests/s, ${errors} errors`);
  for (const [name, list] of Object.entries(times)) {
    list.sort((a, b) => a - b);
    const cost = rows[name] ? `  rows read ${rows[name].read}, written ${rows[name].written}` : "";
    console.log(
      `  ${name.padEnd(10)} p50 ${percentile(list, 50).toFixed(1).padStart(7)} ms  p95 ${percentile(list, 95)
        .toFixed(1)
        .padStart(7)} ms  p99 ${percentile(list, 99).toFixed(1).padStart(7)} ms${cost}`,
    );
  }
}
