# TRIAL ONLY: the same bundle on a self-hosted workerd, with SQLite on local disk.
# Build first (npm run build), then: TRIAL_KEY=... npm run selfhost
using Workerd = import "/workerd/workerd.capnp";

const config :Workerd.Config = (
  services = [
    (name = "vault", worker = .vault),
    (name = "storage", disk = (path = "./data", writable = true)),
  ],
  sockets = [(name = "http", address = "127.0.0.1:8787", http = (), service = "vault")],
);

const vault :Workerd.Worker = (
  modules = [(name = "index.js", esModule = embed "dist/index.js")],
  compatibilityDate = "2026-11-01",
  durableObjectNamespaces = [(className = "VaultDO", uniqueKey = "mmo-cpg-vault-trial", enableSql = true)],
  durableObjectStorage = (localDisk = "storage"),
  bindings = [
    (name = "VAULT", durableObjectNamespace = "VaultDO"),
    (name = "TRIAL_KEY", fromEnvironment = "TRIAL_KEY"),
    (name = "TEST_HOOKS", fromEnvironment = "TEST_HOOKS"),
  ],
);
