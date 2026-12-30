import { useEffect, useState } from "react";
import { spaceWords } from "../itemDisplay";
import { getShopListing, buyShopItem, sellShopItem, type ShopListing } from "../api";
import { GamePicker, gameName, useGame, type GameId } from "../games";

export default function ShopView({
  onBalanceChange,
  onItemsChanged,
}: {
  onBalanceChange?: (balance: number) => void;
  onItemsChanged?: () => void;
}) {
  const [listings, setListings] = useState<ShopListing[]>([]);
  const [status, setStatus] = useState<string | null>(null);
  const [loading, setLoading] = useState(true);
  const [submitting, setSubmitting] = useState(false);
  const [gameId, setGameId] = useGame();

  useEffect(() => {
    // A slow answer for a game no longer chosen is dropped.
    let cancelled = false;
    getShopListing(gameId)
      .then((loaded) => {
        if (!cancelled) setListings(loaded);
      })
      .catch((err) => {
        if (!cancelled) setStatus(err instanceof Error ? err.message : "Failed to load shop");
      })
      .finally(() => {
        if (!cancelled) setLoading(false);
      });
    return () => {
      cancelled = true;
    };
  }, [gameId]);

  function chooseGame(id: GameId) {
    // The old game's rows must not be traded under the new game's id.
    setListings([]);
    setStatus(null);
    setGameId(id);
  }

  async function handleSell(subcategory: string) {
    setSubmitting(true);
    try {
      const { balance } = await sellShopItem(gameId, subcategory, 1);
      setStatus(`Sold 1 ${spaceWords(subcategory)}`);
      onBalanceChange?.(balance);
      onItemsChanged?.();
    } catch (err) {
      setStatus(err instanceof Error ? err.message : "Sell failed");
    } finally {
      setSubmitting(false);
    }
  }

  async function handleBuy(subcategory: string) {
    setSubmitting(true);
    try {
      const { balance } = await buyShopItem(gameId, subcategory, 1);
      setStatus(`Bought 1 ${spaceWords(subcategory)}`);
      onBalanceChange?.(balance);
      onItemsChanged?.();
    } catch (err) {
      setStatus(err instanceof Error ? err.message : "Buy failed");
    } finally {
      setSubmitting(false);
    }
  }

  if (loading) return <p>Loading…</p>;

  return (
    <div>
      <h2>{gameName(gameId)} Resource Shop</h2>
      <GamePicker value={gameId} onChange={chooseGame} disabled={submitting} />
      <ul className="shop-list">
        {listings.map((l) => (
          <li key={l.subcategory} className="shop-row">
            <span className="shop-item">
              <strong>{spaceWords(l.subcategory)}</strong>
              <span className="shop-price">
                — {l.sellPrice > 0 ? `sell ${l.sellPrice} / buy ${l.buyPrice}` : `buy ${l.buyPrice}`}
              </span>
            </span>{" "}
            {l.sellPrice > 0 && (
              <>
                <button onClick={() => handleSell(l.subcategory)} disabled={submitting}>
                  Sell 1 {spaceWords(l.subcategory)}
                </button>{" "}
              </>
            )}
            <button onClick={() => handleBuy(l.subcategory)} disabled={submitting}>
              Buy 1 {spaceWords(l.subcategory)}
            </button>
          </li>
        ))}
      </ul>
      {status && <p className="notice">{status}</p>}
    </div>
  );
}
