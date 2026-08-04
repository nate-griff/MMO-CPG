import { useEffect, useState } from "react";
import {
  getMe,
  getMyItems,
  getWallet,
  getVaultCapacity,
  purchaseSlots,
  type Player,
  type CanonicalItem,
  type Wallet,
  type VaultCapacity,
} from "./api";
import ItemsView from "./views/ItemsView";
import LinkView from "./views/LinkView";
import CheckoutView from "./views/CheckoutView";
import ShopView from "./views/ShopView";

export default function App() {
  const [player, setPlayer] = useState<Player | null>(null);
  const [items, setItems] = useState<CanonicalItem[]>([]);
  const [wallet, setWallet] = useState<Wallet | null>(null);
  const [capacity, setCapacity] = useState<VaultCapacity | null>(null);
  const [loading, setLoading] = useState(true);
  const [error, setError] = useState<string | null>(null);
  const [purchaseError, setPurchaseError] = useState<string | null>(null);
  const [purchasing, setPurchasing] = useState(false);
  const [view, setView] = useState<"items" | "link" | "checkout" | "shop">("items");

  useEffect(() => {
    getMe()
      .then(async (p) => {
        setPlayer(p);
        if (p) {
          const [fetchedItems, fetchedWallet, fetchedCapacity] = await Promise.all([
            getMyItems(),
            getWallet(),
            getVaultCapacity(),
          ]);
          setItems(fetchedItems);
          setWallet(fetchedWallet);
          setCapacity(fetchedCapacity);
        }
      })
      .catch((err) => setError(err instanceof Error ? err.message : "Something went wrong"))
      .finally(() => setLoading(false));
  }, []);

  async function handleBuySlots() {
    setPurchaseError(null);
    setPurchasing(true);
    try {
      const result = await purchaseSlots();
      setWallet({ balance: result.balance });
      const refreshedCapacity = await getVaultCapacity();
      setCapacity(refreshedCapacity);
    } catch (err) {
      setPurchaseError(err instanceof Error ? err.message : "Purchase failed");
    } finally {
      setPurchasing(false);
    }
  }

  if (loading) return <p>Loading…</p>;

  if (error) return <p>Error: {error}</p>;

  if (!player) {
    return (
      <main>
        <h1>MMO CPG</h1>
        <a href="/auth/discord/login">Log in with Discord</a>
      </main>
    );
  }

  return (
    <main>
      <h1>Welcome, {player.username}</h1>

      {wallet && <p>Coins: {wallet.balance}</p>}
      {capacity && (
        <p>
          Vault: {capacity.used}/{capacity.slots} slots
        </p>
      )}
      {capacity && !capacity.atMax && (
        <button onClick={handleBuySlots} disabled={purchasing}>
          Buy +{capacity.slotsPerBand} slots ({capacity.nextBandCost} coins)
        </button>
      )}
      {capacity?.atMax && <p>Vault capacity is at maximum.</p>}
      {purchaseError && <p>{purchaseError}</p>}

      <nav>
        <button onClick={() => setView("items")}>Items</button>
        <button onClick={() => setView("link")}>Link Device</button>
        <button onClick={() => setView("checkout")}>Checkout</button>
        <button onClick={() => setView("shop")}>Shop</button>
      </nav>

      {view === "items" && (
        <>
          <h2>Your items</h2>
          <ItemsView items={items} />
        </>
      )}

      {view === "link" && <LinkView />}

      {view === "checkout" && <CheckoutView />}

      {view === "shop" && <ShopView />}
    </main>
  );
}
