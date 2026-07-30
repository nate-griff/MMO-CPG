import { useEffect, useState } from "react";
import { getMe, getMyItems, type Player, type CanonicalItem } from "./api";

export default function App() {
  const [player, setPlayer] = useState<Player | null>(null);
  const [items, setItems] = useState<CanonicalItem[]>([]);
  const [loading, setLoading] = useState(true);

  useEffect(() => {
    getMe()
      .then(async (p) => {
        setPlayer(p);
        if (p) setItems(await getMyItems());
      })
      .finally(() => setLoading(false));
  }, []);

  if (loading) return <p>Loading…</p>;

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
      <h2>Your items</h2>
      {items.length === 0 ? (
        <p>No items yet.</p>
      ) : (
        <ul>
          {items.map((item) => (
            <li key={item.id}>{item.subcategory}</li>
          ))}
        </ul>
      )}
    </main>
  );
}
