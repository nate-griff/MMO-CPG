import { useEffect, useState, type ChangeEvent } from "react";
import { getBackup, getBackupStatus, restoreBackup, type VaultTotals } from "../../adminApi";

const describe = (t: VaultTotals) => `${t.players} players, ${t.items} items (${t.units} in all), ${t.coins} coins`;

interface Chosen {
  text: string;
  madeAt: string;
  totals: VaultTotals;
}

const readText = (file: File) =>
  new Promise<string>((resolve, reject) => {
    const reader = new FileReader();
    reader.onload = () => resolve(reader.result as string);
    reader.onerror = () => reject(reader.error);
    reader.readAsText(file);
  });

async function readBackupFile(file: File): Promise<Chosen> {
  const text = await readText(file);
  const parsed = JSON.parse(text) as { format?: string; madeAt?: string; totals?: VaultTotals };
  if (parsed.format !== "mmo-cpg-vault-backup" || !parsed.totals || !parsed.madeAt) throw new Error("not a backup");
  return { text, madeAt: parsed.madeAt, totals: parsed.totals };
}

/** Saves a copy of the vault to the administrator's computer. */
async function download(): Promise<void> {
  const { name, file } = await getBackup();
  const url = URL.createObjectURL(file);
  const link = document.createElement("a");
  link.href = url;
  link.download = name;
  link.click();
  URL.revokeObjectURL(url);
}

export default function BackupPanel() {
  const [current, setCurrent] = useState<{ totals: VaultTotals; empty: boolean } | null>(null);
  const [chosen, setChosen] = useState<Chosen | null>(null);
  const [confirmation, setConfirmation] = useState("");
  const [busy, setBusy] = useState(false);
  const [status, setStatus] = useState<string | null>(null);
  const [restored, setRestored] = useState<VaultTotals | null>(null);

  const load = () =>
    getBackupStatus()
      .then(setCurrent)
      .catch((err) => setStatus(err instanceof Error ? err.message : "Failed to load the vault's totals"));

  useEffect(() => {
    load();
  }, []);

  async function run(work: () => Promise<void>) {
    setBusy(true);
    setStatus(null);
    try {
      await work();
    } catch (err) {
      setStatus(err instanceof Error ? err.message : "That did not work");
    } finally {
      setBusy(false);
    }
  }

  async function choose(event: ChangeEvent<HTMLInputElement>) {
    const file = event.target.files?.[0];
    setChosen(null);
    setConfirmation("");
    setStatus(null);
    if (!file) return;
    try {
      setChosen(await readBackupFile(file));
      await load();
    } catch {
      setStatus("That file is not a vault backup.");
    }
  }

  const restore = () =>
    run(async () => {
      const replace = !current!.empty;
      // What is about to be replaced stays with the administrator.
      if (replace) await download();
      setRestored(await restoreBackup(chosen!.text, replace));
    });

  if (restored) {
    return (
      <section className="panel">
        <h3>Restored</h3>
        <p>The vault now holds {describe(restored)}. Everyone has to sign in again.</p>
        <a className="button" href="/auth/discord/login">
          Log in with Discord
        </a>
      </section>
    );
  }

  return (
    <>
      <section className="panel">
        <h3>Download a backup</h3>
        <p>
          One file with every player, item and coin. It names your players, so keep it private. Sign-ins and link codes
          are left out.
        </p>
        <button type="button" className="primary" disabled={busy} onClick={() => run(download)}>
          Download backup
        </button>
      </section>
      <section className="panel">
        <h3>Restore a backup</h3>
        <p>
          Restoring replaces everything in the vault with what the file holds. Anything players did after the file was
          made is undone in the vault, but not in their games, so an item they took out since then exists twice.
        </p>
        <label>
          Backup file <input type="file" accept="application/json,.json" onChange={choose} />
        </label>
        {chosen && current && (
          <>
            <p>
              The file, made {new Date(chosen.madeAt).toLocaleString()}: {describe(chosen.totals)}.
              <br />
              The vault now: {describe(current.totals)}.
            </p>
            {!current.empty && (
              <p>
                <label>
                  A copy of the vault as it is now downloads first. Type <code>replace</code> to go on{" "}
                  <input value={confirmation} onChange={(e) => setConfirmation(e.target.value)} />
                </label>
              </p>
            )}
            <button
              type="button"
              className="danger"
              disabled={busy || (!current.empty && confirmation.trim().toLowerCase() !== "replace")}
              onClick={restore}
            >
              Restore
            </button>
          </>
        )}
      </section>
      {status && <p className="notice">{status}</p>}
    </>
  );
}
