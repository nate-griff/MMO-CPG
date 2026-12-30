import { useState } from "react";
import { getCoinLoops, type CoinLoop } from "../../adminApi";

const amounts = (items: Record<string, number>) =>
  Object.entries(items)
    .map(([item, count]) => `${count} x ${item.replace(/_/g, " ")}`)
    .join(" and ");

/** Checks the saved prices for ways to make coins in the game from bought goods. */
export default function CoinLoopsPanel({ gameId }: { gameId: string }) {
  const [loops, setLoops] = useState<CoinLoop[] | null>(null);
  const [busy, setBusy] = useState(false);
  const [error, setError] = useState<string | null>(null);

  async function check() {
    setBusy(true);
    setError(null);
    try {
      setLoops(await getCoinLoops(gameId));
    } catch (err) {
      setError(err instanceof Error ? err.message : "The check failed");
    } finally {
      setBusy(false);
    }
  }

  return (
    <section className="panel">
      <h3>Coin loops</h3>
      <p>
        Looks for ways to earn too much from goods bought from the shop, at the saved prices and without villager
        discounts: any gain by crafting or smelting alone, or more than a quarter over the cost through villager trades.
        It only knows the crafts and trades written into it.
      </p>
      <button type="button" disabled={busy} onClick={check}>
        Check prices
      </button>
      {error && <p role="alert">{error}</p>}
      {loops &&
        (loops.length === 0 ? (
          <p>None found.</p>
        ) : (
          <div className="table-scroll">
            <table>
              <thead>
                <tr>
                  <th>How</th>
                  <th>Buy</th>
                  <th>Sell</th>
                  <th>Costs</th>
                  <th>Pays</th>
                </tr>
              </thead>
              <tbody>
                {loops.map((loop) => (
                  <tr key={amounts(loop.to)}>
                    <td>{loop.how}</td>
                    <td>{amounts(loop.from)}</td>
                    <td>{amounts(loop.to)}</td>
                    <td>{loop.cost}</td>
                    <td>{loop.paid}</td>
                  </tr>
                ))}
              </tbody>
            </table>
          </div>
        ))}
    </section>
  );
}
