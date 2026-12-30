# The vault on workerd, the Cloudflare Workers runtime, without Cloudflare.
# The image holds this file next to entry.js and public/. See README.md.
using Workerd = import "/workerd/workerd.capnp";

const config :Workerd.Config = (
  services = [
    (name = "vault", worker = .vault),
    # The database.
    (name = "data", disk = (path = "/data", writable = true)),
    # The built dashboard.
    (name = "files", disk = (path = "/app/public")),
    # Outgoing calls, which are only to Discord's sign-in.
    (name = "internet", network = (allow = ["public", "private"], tlsOptions = (trustBrowserCas = true))),
  ],
  sockets = [(name = "http", address = "0.0.0.0:8080", http = (), service = "vault")],
);

# The compatibility date matches ../wrangler.jsonc. Its nodejs_compat flag is on
# by default at that date, and workerd refuses to be told so.
const vault :Workerd.Worker = (
  modules = [(name = "entry.js", esModule = embed "entry.js")],
  compatibilityDate = "2026-11-01",
  # The database file is found by uniqueKey and the class name. Changing either
  # one starts an empty vault.
  durableObjectNamespaces = [(className = "VaultDO", uniqueKey = "mmo-cpg-vault", enableSql = true)],
  durableObjectStorage = (localDisk = "data"),
  globalOutbound = "internet",
  # Every setting in ../src/env.ts is listed here, or the vault never sees it.
  bindings = [
    (name = "VAULT", durableObjectNamespace = "VaultDO"),
    (name = "FILES", service = "files"),
    (name = "BASE_URL", fromEnvironment = "BASE_URL"),
    (name = "ADMIN_BASE_URL", fromEnvironment = "ADMIN_BASE_URL"),
    (name = "DISCORD_CLIENT_ID", fromEnvironment = "DISCORD_CLIENT_ID"),
    (name = "DISCORD_CLIENT_SECRET", fromEnvironment = "DISCORD_CLIENT_SECRET"),
    (name = "ADMIN_DISCORD_IDS", fromEnvironment = "ADMIN_DISCORD_IDS"),
    (name = "ADMIN_PLAYER_IDS", fromEnvironment = "ADMIN_PLAYER_IDS"),
    (name = "WEBAUTHN_RP_ID", fromEnvironment = "WEBAUTHN_RP_ID"),
    (name = "VERSION", fromEnvironment = "VERSION"),
    (name = "CLIENT_ADDRESS_HEADER", fromEnvironment = "CLIENT_ADDRESS_HEADER"),
  ],
);
