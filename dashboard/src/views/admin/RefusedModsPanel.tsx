import { useEffect, useState } from "react";
import { getRefusedMods, setModBlocked, type RefusedMod } from "../../adminApi";

// Stardew Valley is the only game whose adapter refuses other mods.
const GAME = "stardew";

export default function RefusedModsPanel() {
  const [mods, setMods] = useState<RefusedMod[]>([]);
  const [loading, setLoading] = useState(true);
  const [loadError, setLoadError] = useState<string | null>(null);
  const [status, setStatus] = useState<string | null>(null);
  const [busy, setBusy] = useState(false);

  useEffect(() => {
    getRefusedMods(GAME)
      .then(setMods)
      .catch((err) => setLoadError(err instanceof Error ? err.message : "Failed to load mods"))
      .finally(() => setLoading(false));
  }, []);

  async function toggle(mod: RefusedMod) {
    const blocked = !mod.blocked;
    setBusy(true);
    setStatus(null);
    try {
      await setModBlocked(GAME, mod.id, blocked);
      setMods((prev) => prev.map((other) => (other.id === mod.id ? { ...other, blocked } : other)));
      setStatus(blocked ? `Blocked ${mod.name} again.` : `Unblocked ${mod.name}.`);
    } catch (err) {
      setStatus(err instanceof Error ? err.message : "Request failed");
    } finally {
      setBusy(false);
    }
  }

  if (loading) return <p className="panel">Loading refused mods…</p>;
  if (loadError) return <p className="panel">{loadError}</p>;

  return (
    <section className="panel">
      <h3>Refused Stardew Valley mods</h3>
      <p>
        MMO CPG turns itself off beside these, because it relies on a farm being saved only overnight and they can save
        during the day.
      </p>
      <p>
        <strong>Unblocking is at your own risk.</strong> A mid-day save can make items or coins count wrongly, for example
        leaving a player with both an item and the coins for it.
      </p>
      <p>
        A change applies to every player of this vault, the next time they load their farm. A player whose game cannot
        reach the vault keeps the last setting it got.
      </p>
      <div className="table-scroll">
        <table>
          <thead>
            <tr>
              <th>Mod</th>
              <th>Why it is refused</th>
              <th>Now</th>
              <th />
            </tr>
          </thead>
          <tbody>
            {mods.map((mod) => (
              <tr key={mod.id}>
                <td title={mod.id}>{mod.name}</td>
                <td>{mod.reason}</td>
                <td>{mod.blocked ? "Blocked" : "Unblocked"}</td>
                <td>
                  <button
                    type="button"
                    disabled={busy}
                    aria-label={`${mod.blocked ? "Unblock" : "Block again"} ${mod.name}`}
                    onClick={() => toggle(mod)}
                  >
                    {mod.blocked ? "Unblock" : "Block again"}
                  </button>
                </td>
              </tr>
            ))}
          </tbody>
        </table>
      </div>
      {status && <p className="notice">{status}</p>}
    </section>
  );
}
