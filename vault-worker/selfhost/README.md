# Self-hosting the vault without Cloudflare

One container runs the same vault code that runs on Cloudflare, on
[workerd](https://github.com/cloudflare/workerd), the runtime Cloudflare uses.
No Cloudflare account is needed. Cloudflare is still the first-party way to host
it, and what production uses: see [the vault's README](../README.md#deploying).

You need Docker with Compose 2.18 or newer, and a
[Discord application](https://discord.com/developers/applications), which players
sign in with. All commands here run in this folder.

## Try it on one machine

1. In the Discord application, add both of these as redirects:
   `http://localhost:8080/auth/discord/callback` and
   `http://127.0.0.1:8080/auth/discord/callback`.
2. Copy `env.example` to `.env` and fill in the Discord client ID, client secret
   and your own Discord user ID.
3. Build and start it:

       docker compose up -d --build

Players sign in at `http://localhost:8080`, which is also the mods' default
address. The admin site is `http://127.0.0.1:8080`. Approve each player on its
**Players** tab. Only this machine can connect.

## Put it online

1. Point two host names at the machine, such as `vault.example.com` and
   `vault-admin.example.com`, and open ports 80 and 443.
2. In `.env`, set the two addresses with `https://`, and add a line that makes
   every command here include [Caddy](https://caddyserver.com), which gets the
   certificates:

       BASE_URL=https://vault.example.com
       ADMIN_BASE_URL=https://vault-admin.example.com
       COMPOSE_FILE=compose.yaml:compose.https.yaml

3. In the Discord application, add `<address>/auth/discord/callback` for both.
4. Start it:

       docker compose up -d --build

5. Set the new address in each mod and game server, then link.

The admin site is reachable by anyone who knows its name. What protects it is
the sign-in: only the accounts in `ADMIN_DISCORD_IDS` and `ADMIN_PLAYER_IDS`
get in. There is no Cloudflare Access in front of it. For a second lock, add one to the admin address
in [Caddyfile](Caddyfile), or in your own proxy.

### With your own reverse proxy

Leave `compose.https.yaml` out and forward both host names to
`127.0.0.1:8080`. The proxy must:

- pass the `Host` header as the browser sent it, since the vault tells the player
  and admin sites apart by it;
- set a header such as `X-Real-IP` to the client's address on every request,
  replacing what the client sent. Name that header in `CLIENT_ADDRESS_HEADER` in
  `.env`. Without it, everyone shares one rate limit.

With nginx, that is `proxy_set_header Host $http_host;` and
`proxy_set_header X-Real-IP $remote_addr;`. For the admin address, also set
`client_max_body_size 32m;`: nginx refuses uploads over 1 MB by default, and a
restore on the **Backup** tab can be up to 32 MiB.

## Back up and restore

The admin site's **Backup** tab downloads the whole vault as one file and puts it
back: see [Backups and restore](../../docs/backups.md).

You can also copy the database itself, which needs no sign-in and keeps the
sign-ins too. It is in the volume `mmo-cpg-vault_vault-data`. Stop the vault
while you copy it:

    docker compose stop vault
    docker run --rm -v mmo-cpg-vault_vault-data:/data:ro debian:bookworm-slim tar czf - -C /data . > vault-backup.tar.gz
    docker compose start vault

To restore such a copy, which replaces everything in the vault with it:

    docker compose down
    docker volume rm mmo-cpg-vault_vault-data
    docker compose up --no-start
    docker run --rm -i -v mmo-cpg-vault_vault-data:/data debian:bookworm-slim tar xzf - -C /data < vault-backup.tar.gz
    docker compose up -d

A backup holds your players' data, so keep it private. Keep `.env` with it.

## Update

Back up first. Then get the new code and rebuild:

    git pull
    docker compose up -d --build

The database is migrated when the vault starts, and there is no way back except
a backup made before the update, restored into the older version.

## Limits

- **One container per database.** The vault is one writer. Never run two on the
  same volume.
- **workerd calls its on-disk storage experimental**, and says a later version
  may change it incompatibly. The image runs the version that
  `../package-lock.json` pins, so it changes only when you update. That is why
  you back up first.
- A vault here starts empty. To move one here from Cloudflare, or back, restore
  a file from the **Backup** tab.

## Testing the image

From `vault-worker/`, on Linux, after `npm ci` (the tests use host networking):

    docker build -f selfhost/Dockerfile -t mmo-cpg-vault ..
    VAULT_IMAGE=mmo-cpg-vault npm test

This runs the vault's tests inside the image, with the test-only routes mounted
over the shipped bundle, and checks that data and a pending cleanup survive the
container being killed.

## For developers

`entry.ts` and `host.ts` stand in for what Cloudflare does around the Worker: the
client's address and the static files. `config.capnp` is workerd's counterpart
of `../wrangler.jsonc`. A new setting in `../src/env.ts` has to be listed there
too, and `test/selfhost.test.mjs` fails until it is.
