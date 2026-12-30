import { useEffect, useState } from "react";
import {
  AdminAccessDeniedError,
  AdminUnauthenticatedError,
  getEconomyConfig,
  type VersionedEconomyConfig,
} from "../adminApi";
import EconomyConfigPanel from "./admin/EconomyConfigPanel";
import ShopListingsPanel from "./admin/ShopListingsPanel";
import CoinLoopsPanel from "./admin/CoinLoopsPanel";
import ItemCatalogPanel from "./admin/ItemCatalogPanel";
import LockedItemsPanel from "./admin/LockedItemsPanel";
import GameServersPanel from "./admin/GameServersPanel";
import RefusedModsPanel from "./admin/RefusedModsPanel";
import PlayersPanel from "./admin/PlayersPanel";
import LogPanel from "./admin/LogPanel";
import BackupPanel from "./admin/BackupPanel";
import SignIn from "./SignIn";
import LogOutButton from "./LogOutButton";
import { GamePicker, useGame } from "../games";

type Status = "loading" | "denied" | "unauthenticated" | "error" | "ready";

// AdminView is deliberately not gated behind a separate "am I admin"
// pre-check -- there's no cheap way to know that without calling an admin
// endpoint anyway (see App.tsx's nav, which always renders the Admin
// button). Instead, it attempts to load the economy config on mount, the
// same way the rest of the app treats getMe() returning null as
// logged-out rather than erroring: a 403 here means "not an admin," and
// every /admin/* route shares the same RequireAdmin gate keyed off the
// session's Discord ID, so a successful economy-config load is a reliable
// signal that the panels below will load too.
export default function AdminView() {
  const [gameId, setGameId] = useGame();
  const [tab, setTab] = useState<"vault" | "players" | "log" | "backup">("vault");
  const [status, setStatus] = useState<Status>("loading");
  const [error, setError] = useState<string | null>(null);
  const [economyConfig, setEconomyConfig] = useState<VersionedEconomyConfig | null>(null);

  useEffect(() => {
    let cancelled = false;
    getEconomyConfig()
      .then((loaded) => {
        if (cancelled) return;
        setEconomyConfig(loaded);
        setStatus("ready");
      })
      .catch((err) => {
        if (cancelled) return;
        if (err instanceof AdminAccessDeniedError) {
          setStatus("denied");
        } else if (err instanceof AdminUnauthenticatedError) {
          setStatus("unauthenticated");
        } else {
          setError(err instanceof Error ? err.message : "Failed to load admin data");
          setStatus("error");
        }
      });
    return () => {
      cancelled = true;
    };
  }, []);

  if (status === "loading") return <p className="page-message">Loading…</p>;
  // Logging out is how to come back as an account that has it.
  if (status === "denied") {
    return (
      <div className="page-message">
        <p>You don't have admin access.</p>
        <LogOutButton />
      </div>
    );
  }
  if (status === "unauthenticated") return <SignIn title="MMO CPG Admin" />;
  if (status === "error") return <p className="page-message">Error: {error}</p>;

  return (
    <div className="admin">
      <header className="topbar">
        <span className="brand">MMO CPG</span>
        <h2>Admin</h2>
        <LogOutButton />
      </header>
      <nav className="tabs">
        <button aria-pressed={tab === "vault"} onClick={() => setTab("vault")}>
          Vault
        </button>
        <button aria-pressed={tab === "players"} onClick={() => setTab("players")}>
          Players
        </button>
        <button aria-pressed={tab === "log"} onClick={() => setTab("log")}>
          Log
        </button>
        <button aria-pressed={tab === "backup"} onClick={() => setTab("backup")}>
          Backup
        </button>
      </nav>
      {/* Hidden rather than unmounted, so that a look at the players keeps unsaved rows. */}
      <div hidden={tab !== "vault"}>
        {economyConfig && (
          <EconomyConfigPanel initialConfig={economyConfig.config} initialEtag={economyConfig.etag} />
        )}
        <GamePicker value={gameId} onChange={setGameId} />
        {/* Keyed by game, so that one game's unsaved rows are never saved to another. */}
        <ShopListingsPanel key={`shop-${gameId}`} gameId={gameId} />
        {/* The only game whose crafts and trades are listed. */}
        {gameId === "minecraft" && <CoinLoopsPanel gameId={gameId} />}
        <ItemCatalogPanel key={`catalog-${gameId}`} gameId={gameId} />
        <LockedItemsPanel />
        <GameServersPanel />
        <RefusedModsPanel />
      </div>
      {tab === "players" && <PlayersPanel />}
      {/* Loaded each time it is opened, so it includes changes just made. */}
      {tab === "log" && <LogPanel />}
      {tab === "backup" && <BackupPanel />}
    </div>
  );
}
