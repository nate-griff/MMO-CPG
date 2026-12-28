import { useEffect, useState } from "react";
import {
  getMe,
  getMyItems,
  getWallet,
  getVaultCapacity,
  purchaseSlots,
  setUnauthorizedHandler,
  type Player,
  type CanonicalItem,
  type Wallet,
  type VaultCapacity,
} from "./api";
import ItemsView from "./views/ItemsView";
import LinkView from "./views/LinkView";
import CheckoutView from "./views/CheckoutView";
import ShopView from "./views/ShopView";

const VIEW_STORAGE_KEY = "mmo-cpg:view";
const VIEWS = ["items", "link", "checkout", "shop"] as const;
type View = (typeof VIEWS)[number];

function isView(value: unknown): value is View {
  return typeof value === "string" && (VIEWS as readonly string[]).includes(value);
}

function getInitialView(): View {
  try {
    const stored = localStorage.getItem(VIEW_STORAGE_KEY);
    if (isView(stored)) return stored;
  } catch {
    // localStorage unavailable (e.g. private browsing) — fall back to default.
  }
  return "items";
}

export default function App() {
  const [player, setPlayer] = useState<Player | null>(null);
  const [items, setItems] = useState<CanonicalItem[]>([]);
  const [wallet, setWallet] = useState<Wallet | null>(null);
  const [capacity, setCapacity] = useState<VaultCapacity | null>(null);
  const [loading, setLoading] = useState(true);
  const [error, setError] = useState<string | null>(null);
  const [purchaseError, setPurchaseError] = useState<string | null>(null);
  const [purchasing, setPurchasing] = useState(false);
  const [view, setView] = useState<View>(getInitialView);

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

  // Registered once so api.ts (a plain module with no direct access to React
  // state) can drop the app back to the login screen when a session expires
  // mid-use — the same outcome an ordinary logout produces.
  useEffect(() => {
    setUnauthorizedHandler(() => setPlayer(null));
    return () => setUnauthorizedHandler(() => {});
  }, []);

  // Re-fetches items, and the slot count trades change with them, after a
  // mutation elsewhere (Shop Sell/Buy, Checkout) changes what's in the vault
  // server-side. A failed refresh shouldn't crash the view that triggered it —
  // the mutation itself already succeeded — so this only logs on failure
  // rather than throwing.
  function refreshItems() {
    getMyItems()
      .then(setItems)
      .catch((err) => console.error("Failed to refresh items:", err));
    getVaultCapacity()
      .then(setCapacity)
      .catch((err) => console.error("Failed to refresh vault capacity:", err));
  }

  // Only persist once the player is actually logged in — no point recording a
  // view before the nav that lets them pick one is even rendered.
  useEffect(() => {
    if (!player) return;
    try {
      localStorage.setItem(VIEW_STORAGE_KEY, view);
    } catch {
      // localStorage unavailable (e.g. private browsing) — nothing to do.
    }
  }, [view, player]);

  async function handleBuySlots() {
    setPurchaseError(null);
    setPurchasing(true);
    try {
      const result = await purchaseSlots();
      setWallet({ balance: result.balance });
      setCapacity((prev) => prev && { ...prev, slots: result.slots, used: result.used });
      // The coins are spent by now, so a failure from here on must not read as
      // a failed purchase and invite a second one.
      try {
        setCapacity(await getVaultCapacity());
      } catch (err) {
        console.error("Failed to refresh vault capacity:", err);
        setPurchaseError("Slots bought, but the next price couldn't be loaded. Reload the page before buying more.");
      }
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

      {view === "checkout" && (
        <CheckoutView items={items} onItemsChanged={refreshItems} />
      )}

      {view === "shop" && (
        <ShopView
          onBalanceChange={(balance) => setWallet({ balance })}
          onItemsChanged={refreshItems}
        />
      )}
    </main>
  );
}
