import { useEffect, useState } from "react";
import { getEligibility, createSession, type EligibilityResult } from "../api";

const GAME_ID = "minecraft"; // only game in Phase 1 — see spec Scope

export default function CheckoutView() {
  const [results, setResults] = useState<EligibilityResult[]>([]);
  const [selected, setSelected] = useState<Set<string>>(new Set());
  const [status, setStatus] = useState<string | null>(null);
  const [loading, setLoading] = useState(true);

  useEffect(() => {
    getEligibility(GAME_ID)
      .then(setResults)
      .catch((err) => setStatus(err instanceof Error ? err.message : "Failed to load eligibility"))
      .finally(() => setLoading(false));
  }, []);

  function toggle(itemId: string) {
    setSelected((prev) => {
      const next = new Set(prev);
      if (next.has(itemId)) next.delete(itemId);
      else next.add(itemId);
      return next;
    });
  }

  async function handleCheckout() {
    setStatus(null);
    try {
      await createSession(GAME_ID, Array.from(selected));
      setStatus("Checkout started — claim it in Minecraft.");
    } catch (err) {
      setStatus(err instanceof Error ? err.message : "Checkout failed");
    }
  }

  if (loading) return <p>Loading…</p>;

  return (
    <div>
      <h2>Checkout to Minecraft</h2>
      {results.length === 0 && !status && <p>No items available for checkout.</p>}
      <ul>
        {results.map((r) => (
          <li key={r.itemId}>
            <label htmlFor={r.itemId}>{r.itemId}</label>
            <input
              id={r.itemId}
              aria-label={r.itemId}
              type="checkbox"
              disabled={!r.eligible}
              checked={selected.has(r.itemId)}
              onChange={() => toggle(r.itemId)}
            />
            {!r.eligible && <span> ({r.reason})</span>}
          </li>
        ))}
      </ul>
      <button onClick={handleCheckout} disabled={selected.size === 0}>
        Start Checkout
      </button>
      {status && <p>{status}</p>}
    </div>
  );
}
