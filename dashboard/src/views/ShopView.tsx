import { useEffect, useState } from "react";
import { getShopListing, buyShopItem, sellShopItem, type ShopListing } from "../api";

const GAME_ID = "minecraft";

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

  useEffect(() => {
    getShopListing(GAME_ID)
      .then(setListings)
      .catch((err) => setStatus(err instanceof Error ? err.message : "Failed to load shop"))
      .finally(() => setLoading(false));
  }, []);

  async function handleSell(subcategory: string) {
    setSubmitting(true);
    try {
      const { balance } = await sellShopItem(GAME_ID, subcategory, 1);
      setStatus(`Sold 1 ${subcategory}`);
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
      const { balance } = await buyShopItem(GAME_ID, subcategory, 1);
      setStatus(`Bought 1 ${subcategory}`);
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
      <h2>Minecraft Resource Shop</h2>
      <ul>
        {listings.map((l) => (
          <li key={l.subcategory}>
            {l.subcategory} — sell {l.sellPrice} / buy {l.buyPrice}{" "}
            <button onClick={() => handleSell(l.subcategory)} disabled={submitting}>
              Sell 1 {l.subcategory}
            </button>{" "}
            <button onClick={() => handleBuy(l.subcategory)} disabled={submitting}>
              Buy 1 {l.subcategory}
            </button>
          </li>
        ))}
      </ul>
      {status && <p>{status}</p>}
    </div>
  );
}
