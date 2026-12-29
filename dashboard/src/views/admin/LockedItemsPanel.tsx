import { useEffect, useState } from "react";
import { getLockedItems, resolveLockedItem, type LockedItem, type LockedItemAction } from "../../adminApi";
import { spaceWords } from "../../itemDisplay";

function describe(item: LockedItem): string {
  return `${item.quantity} x ${spaceWords([item.material, item.subcategory].filter(Boolean).join(" "))} (${item.ownerUsername})`;
}

// Neither action can be undone, and only a person can find out whether the
// player still has the item in game, so each confirmation says what goes wrong
// if the admin guesses.
const CONFIRMATIONS: Record<LockedItemAction, string> = {
  return: "If the player still has this item in game, returning it creates a duplicate.",
  discard: "Discarding deletes this item from the vault. This can't be undone.",
};

const DONE: Record<LockedItemAction, string> = {
  return: "Returned to vault",
  discard: "Discarded",
};

export default function LockedItemsPanel() {
  const [items, setItems] = useState<LockedItem[]>([]);
  const [loading, setLoading] = useState(true);
  const [loadError, setLoadError] = useState<string | null>(null);
  const [status, setStatus] = useState<string | null>(null);
  const [resolvingId, setResolvingId] = useState<string | null>(null);

  useEffect(() => {
    getLockedItems()
      .then(setItems)
      .catch((err) => setLoadError(err instanceof Error ? err.message : "Failed to load locked items"))
      .finally(() => setLoading(false));
  }, []);

  async function handleResolve(item: LockedItem, action: LockedItemAction) {
    const verb = action === "return" ? "Return to vault" : "Discard";
    if (!window.confirm(`${verb}: ${describe(item)}?\n\n${CONFIRMATIONS[action]}`)) return;

    setResolvingId(item.id);
    setStatus(null);
    try {
      await resolveLockedItem(item.id, action);
      setItems((prev) => prev.filter((other) => other.id !== item.id));
      setStatus(`${DONE[action]}: ${describe(item)}.`);
    } catch (err) {
      // Includes the vault's 409 "item is no longer locked", when another
      // admin got there first.
      setStatus(err instanceof Error ? err.message : "Resolve failed");
    } finally {
      setResolvingId(null);
    }
  }

  if (loading) return <p className="panel">Loading locked items…</p>;
  if (loadError) return <p className="panel">{loadError}</p>;

  return (
    <section className="panel">
      <h3>Locked items</h3>
      <p>
        The vault could not tell what happened to these: it lost contact with the game, an item it sent was never seen to
        arrive, or an item being imported or sold was not seen to leave the game (those have no session, and paid
        nothing). Check whether the player has an item in game before returning it.
      </p>
      {items.length === 0 ? (
        <p>No locked items.</p>
      ) : (
        <div className="table-scroll">
          <table>
            <thead>
              <tr>
                <th>Owner</th>
                <th>Category</th>
                <th>Subcategory</th>
                <th>Material</th>
                <th>Quantity</th>
                <th>Origin game</th>
                <th>Session</th>
                <th />
              </tr>
            </thead>
            <tbody>
              {items.map((item) => (
                <tr key={item.id}>
                  <td title={item.ownerId}>{item.ownerUsername}</td>
                  <td>{item.category}</td>
                  <td>{spaceWords(item.subcategory)}</td>
                  <td>{spaceWords(item.material ?? "")}</td>
                  <td>{item.quantity}</td>
                  <td>{item.originGame}</td>
                  <td>{item.sessionId}</td>
                  <td>
                    <button type="button" disabled={resolvingId !== null} onClick={() => handleResolve(item, "return")}>
                      Return to vault
                    </button>
                    <button type="button" className="danger" disabled={resolvingId !== null} onClick={() => handleResolve(item, "discard")}>
                      Discard
                    </button>
                  </td>
                </tr>
              ))}
            </tbody>
          </table>
        </div>
      )}
      {status && <p className="notice">{status}</p>}
    </section>
  );
}
