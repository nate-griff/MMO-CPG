# Self-Hosting

How to run your own vault. Each community runs its own; vaults don't connect to each other ([Architecture](Architecture#5-hosting--self-hosting-model)).

## What you need

- **Docker** with Compose.
- **A Discord application** for login, made in the [developer portal](https://discord.com/developers/applications). You need its OAuth2 **Client ID** and **Client Secret**.
- **A public address with TLS**, only if others will use it. `http://localhost:8080` is fine locally.

## Quick start

1. Get the code and copy the example config:

   ```
   git clone https://github.com/nate-griff/MMO-CPG.git
   cd MMO-CPG
   cp .env.example .env
   ```

2. Fill in `.env`. The vault will not start without these four:

   | Variable | What it is |
   |---|---|
   | `DISCORD_CLIENT_ID` | From your Discord application |
   | `DISCORD_CLIENT_SECRET` | From your Discord application. Keep it secret |
   | `BASE_URL` | The address players type to reach the vault, such as `https://vault.example.com` |
   | `ADMIN_BASE_URL` | The admin dashboard's address, such as `http://localhost:8081`. Required even if you never use it |

   Optional: `PORT` (8080), `ADMIN_PORT` (8081), `DB_PATH` (`vault.db`, stored in `/data`), `ADMIN_DISCORD_IDS`, and the two [proxy settings](#putting-it-on-the-internet).

3. In your Discord application, add the redirect `<BASE_URL>/auth/discord/callback`, exactly.
4. Run `docker compose up --build -d`.
5. Open `BASE_URL` and log in. `GET /healthz` returns `200` when the vault is up.

Your data is one SQLite file in the `vault-data` volume. **To back up, stop the vault first,** then copy `vault.db` with any `vault.db-wal` and `vault.db-shm` beside it.

## Connecting the game mods

- **Minecraft:** players set your `BASE_URL` under **Vault Settings** on the title screen ([Minecraft Adapter](Minecraft-Adapter)). To let players use a dedicated server without operator rights, add it under [Game servers](Admin-Dashboard#game-servers) and follow the [server setup](https://github.com/nate-griff/MMO-CPG/blob/main/docs/minecraft-server.md).
- **Stardew Valley:** players put your address in the mod's `config.json` ([Stardew Adapter](Stardew-Adapter#installing)).

## Putting it on the internet

The vault serves plain HTTP. Put a reverse proxy or tunnel (Caddy, nginx, Cloudflare Tunnel) in front to terminate HTTPS and forward to `PORT`.

- Set `BASE_URL` to the public HTTPS address and register its callback with Discord.
- Browser writes from any other address are refused with `403`. If your proxy rewrites `Host`, make sure `BASE_URL` and `ADMIN_BASE_URL` are the addresses you actually use.
- With the proxy on the same machine, set `PLAYER_PUBLISH=127.0.0.1:8080` so the proxy is the only way in, and `CLIENT_IP_HEADER` to the header carrying the player's address (`CF-Connecting-IP` for Cloudflare). Set the header only when nothing can bypass the proxy.
- With the proxy on another machine, use a firewall. Note that [Docker's published ports bypass ufw](https://docs.docker.com/engine/network/packet-filtering-firewalls/).

Details are in [RELEASING.md](https://github.com/nate-griff/MMO-CPG/blob/main/RELEASING.md#self-hosting-behind-a-reverse-proxy-or-tunnel). The proxy settings have not been tried with a real tunnel.

Before running a public server, read [#120](https://github.com/nate-griff/MMO-CPG/issues/120): questions about Mojang's usage terms are still open.

## Exposing the admin surface

The [admin dashboard](Admin-Dashboard) is **unreachable from outside the host by default**. To expose it you need all three:

1. Set `ADMIN_BASE_URL` to its own hostname, such as `https://vault-admin.example.com` (not a path or port on `BASE_URL`).
2. Add `<ADMIN_BASE_URL>/auth/discord/callback` as a second redirect on the same Discord application.
3. Point a reverse proxy at `ADMIN_PORT`. The shipped `docker-compose.yml` publishes it on loopback only, so a proxy on another machine means editing that mapping.

Then add your ID to `ADMIN_DISCORD_IDS` and restart ([getting in](Admin-Dashboard#getting-in)).

## Upgrading

1. Stop the vault and back up.
2. `git fetch`, check out the release tag and run `docker compose up --build -d`.
3. Database changes apply at startup. To roll back, restore the backup and run the old version.

Each release is also published as `ghcr.io/nate-griff/mmo-cpg-vault:<version>`; `latest` moves only on full releases.

### Upgrade notes

Always update the vault before the mods. Full notes are in [RELEASING.md](https://github.com/nate-griff/MMO-CPG/blob/main/RELEASING.md#upgrade-notes).

| Coming from | What to know |
|---|---|
| `v0.2.1` | Items, coins and links are kept. A `v0.2.1` Minecraft jar still works |
| `v0.2.0` | Crop prices change. A crop you edited, added or removed in any game keeps its old prices |
| `v0.1.2` | Older mods keep working, but players need the new mod to use a server's vault. Stacks may take more slots. Saving the Minecraft shop may be refused until you change that crop's Stardew price too |
| `v0.1.2-rc.2` or earlier | Update every Minecraft install. Some default prices change |

The rows add up: coming from an older version, read the rows above yours too.

## Troubleshooting

- **`missing required environment variables`:** fill them in `.env`. `ADMIN_BASE_URL` is the one people forget.
- **Discord `redirect_uri` error:** the registered redirect must match `<BASE_URL>/auth/discord/callback` exactly, and `BASE_URL` must be how you reach the site.
- **Admin page won't load or denies you:** check the three steps above and that `ADMIN_DISCORD_IDS` holds your numeric ID.
- **Port already in use:** set `PLAYER_PUBLISH` to another port, or edit the admin mapping in `docker-compose.yml`.
- **`CHECK constraint failed` after upgrading from before `v0.1.2-rc.2`:** a shop listing has a negative price ([fix](https://github.com/nate-griff/MMO-CPG/blob/main/RELEASING.md#v012-rc2-vault-fails-to-start-with-a-check-constraint-failed-error)).
- **Anything else:** `docker compose logs vault`.
