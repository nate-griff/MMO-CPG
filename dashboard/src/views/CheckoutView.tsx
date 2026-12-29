import { useEffect, useMemo, useState } from "react";
import {
  getEligibility,
  createSession,
  type CanonicalItem,
  type EligibilityResult,
} from "../api";
import { formatItemName } from "../itemDisplay";
import { GamePicker, gameName, useGame, type GameId } from "../games";

/**
 * @param items the player's vault items, passed down from App rather than
 *              fetched again here: App already holds the result of
 *              `getMyItems()` for the items view, and eligibility results carry
 *              nothing but an id, so this view needs that list to name a row.
 * @param onItemsChanged called after a successful checkout so App can
 *              re-fetch `items` — a checkout flips affected items from
 *              Stored to CheckedOut server-side, and without this the items
 *              list would silently show stale state. This view drops the
 *              checked-out rows from its own list itself.
 */
export default function CheckoutView({
  items,
  onItemsChanged,
}: {
  items: CanonicalItem[];
  onItemsChanged?: () => void;
}) {
  const [results, setResults] = useState<EligibilityResult[]>([]);
  const [selected, setSelected] = useState<Set<string>>(new Set());
  const [status, setStatus] = useState<string | null>(null);
  const [loading, setLoading] = useState(true);
  const [submitting, setSubmitting] = useState(false);

  const [gameId, setGameId] = useGame();

  const itemsById = useMemo(
    () => new Map(items.map((item) => [item.id, item])),
    [items],
  );

  useEffect(() => {
    // A slow answer for a game no longer chosen is dropped.
    let cancelled = false;
    getEligibility(gameId)
      .then((loaded) => {
        if (!cancelled) setResults(loaded);
      })
      .catch((err) => {
        if (!cancelled) setStatus(err instanceof Error ? err.message : "Failed to load eligibility");
      })
      .finally(() => {
        if (!cancelled) setLoading(false);
      });
    return () => {
      cancelled = true;
    };
  }, [gameId]);

  function chooseGame(id: GameId) {
    setResults([]);
    setSelected(new Set());
    setStatus(null);
    setGameId(id);
  }

  function toggle(itemId: string) {
    setSelected((prev) => {
      const next = new Set(prev);
      if (next.has(itemId)) next.delete(itemId);
      else next.add(itemId);
      return next;
    });
  }

  async function handleCheckout() {
    const itemIds = new Set(selected);
    setSubmitting(true);
    setStatus(null);
    try {
      await createSession(gameId, Array.from(itemIds));
      // These are out of the vault now, so offering them again could only fail.
      setResults((prev) => prev.filter((r) => !itemIds.has(r.itemId)));
      setSelected((prev) => new Set(Array.from(prev).filter((id) => !itemIds.has(id))));
      setStatus(`Checkout started — claim it in ${gameName(gameId)}.`);
      onItemsChanged?.();
    } catch (err) {
      setStatus(err instanceof Error ? err.message : "Checkout failed");
    } finally {
      setSubmitting(false);
    }
  }

  if (loading) return <p>Loading…</p>;

  return (
    <div>
      <h2>Checkout to {gameName(gameId)}</h2>
      <GamePicker value={gameId} onChange={chooseGame} disabled={submitting} />
      {results.length === 0 && !status && <p>No items available for checkout.</p>}
      <ul className="checkout-list">
        {results.map((r) => {
          const item = itemsById.get(r.itemId);
          // The two fetches are not atomic, so eligibility can name an item the
          // list no longer has. Showing the raw id is ugly but it still lets the
          // player check the row out — dropping it would silently lose an item.
          const name = item ? formatItemName(item) : r.itemId;
          return (
            <li key={r.itemId} className="checkout-row" data-ineligible={!r.eligible || undefined}>
              <input
                id={r.itemId}
                type="checkbox"
                disabled={!r.eligible}
                checked={selected.has(r.itemId)}
                onChange={() => toggle(r.itemId)}
              />
              <label htmlFor={r.itemId} className="checkout-name">
                {name}
              </label>
              {item && <span className="badge badge-tier">T{item.tier}</span>}
              {/* A stack count reads the same everywhere: mono, unboxed. The
                  tier chip stays the only badge on the row. */}
              {item && item.quantity > 1 && <span className="item-qty">x{item.quantity}</span>}
              {!r.eligible && <span className="checkout-reason">({r.reason})</span>}
            </li>
          );
        })}
      </ul>
      <button className="primary" onClick={handleCheckout} disabled={selected.size === 0 || submitting}>
        Start Checkout
      </button>
      {status && <p className="notice">{status}</p>}
    </div>
  );
}
