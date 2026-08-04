import { useEffect, useState } from "react";
import { getShopListing, buyShopItem, sellShopItem, type ShopListing } from "../api";

const GAME_ID = "minecraft";

export default function ShopView() {
  const [listings, setListings] = useState<ShopListing[]>([]);
  const [status, setStatus] = useState<string | null>(null);
  const [loading, setLoading] = useState(true);

  useEffect(() => {
    getShopListing(GAME_ID)
      .then(setListings)
      .catch((err) => setStatus(err instanceof Error ? err.message : "Failed to load shop"))
      .finally(() => setLoading(false));
  }, []);

  async function handleSell(subcategory: string) {
    try {
      await sellShopItem(GAME_ID, subcategory, 1);
      setStatus(`Sold 1 ${subcategory}`);
    } catch (err) {
      setStatus(err instanceof Error ? err.message : "Sell failed");
    }
  }

  async function handleBuy(subcategory: string) {
    try {
      await buyShopItem(GAME_ID, subcategory, 1);
      setStatus(`Bought 1 ${subcategory}`);
    } catch (err) {
      setStatus(err instanceof Error ? err.message : "Buy failed");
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
            <button onClick={() => handleSell(l.subcategory)} aria-label={`Sell 1 ${l.subcategory}`}>Sell 1</button>{" "}
            <button onClick={() => handleBuy(l.subcategory)} aria-label={`Buy 1 ${l.subcategory}`}>Buy 1</button>
          </li>
        ))}
      </ul>
      {status && <p>{status}</p>}
    </div>
  );
}
