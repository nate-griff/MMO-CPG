// Prepares a vault started with `run.mjs --serve` for the dedicated-server test:
// a player with coins, a dashboard session for them and a registered game
// server. Prints the session token and the server's id and secret, one per line.
import { makePlayer, makeServer, makeSession } from "./harness.mjs";

const player = await makePlayer({ discordId: "test", balance: 1_000_000 });
const server = await makeServer("minecraft");
console.log([await makeSession(player.id), server.id, server.secret].join("\n"));
