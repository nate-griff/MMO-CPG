// Prepares a vault started with `run.mjs --serve` for the dedicated-server test:
// a player with coins, a dashboard session for them and a registered game
// server. Prints the session token and the server's id and secret, one per line.
import { createHash, randomBytes } from "node:crypto";
import { makePlayer, makeSession, sql } from "./harness.mjs";

const player = await makePlayer({ discordId: "test", balance: 1_000_000 });
// The client test reads this id and name back.
const server = { id: "test-server", secret: randomBytes(32).toString("hex") };
await sql([
  "INSERT INTO game_servers (id, name, game_id, secret_hash) VALUES (?, 'Test server', 'minecraft', ?)",
  server.id,
  createHash("sha256").update(server.secret).digest("hex"),
]);
console.log([await makeSession(player.id), server.id, server.secret].join("\n"));
