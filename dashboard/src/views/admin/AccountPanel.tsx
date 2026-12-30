import { useEffect, useState } from "react";
import { getAccount, liftSuspension, suspendAccount, type AccountHistory } from "../../adminApi";
import { gameName } from "../../games";
import { spaceWords } from "../../itemDisplay";

const when = (value: string | null) => (value ? new Date(value).toLocaleString() : "still open");

const reasons: Record<string, string> = {
  shop_buy: "Bought",
  shop_sell: "Sold from the vault",
  shop_sell_direct: "Sold from a game",
  slot_purchase: "Bought vault slots",
};

type Trade = AccountHistory["transactions"][number];

function what(trade: Trade): string {
  const label = reasons[trade.reason] ?? trade.reason;
  if (!trade.subcategory) return label;
  return `${label}: ${trade.quantity} x ${spaceWords(trade.subcategory)}, ${gameName(trade.gameId ?? "")}`;
}

/** One player's vault and history, with suspension. */
export default function AccountPanel({
  playerId,
  onClose,
  onChange,
}: {
  playerId: string;
  onClose: () => void;
  onChange: () => void;
}) {
  const [account, setAccount] = useState<AccountHistory | null>(null);
  const [error, setError] = useState<string | null>(null);
  const [reason, setReason] = useState("");
  const [busy, setBusy] = useState(false);

  const failed = (err: unknown) => setError(err instanceof Error ? err.message : "Request failed");

  useEffect(() => {
    setAccount(null);
    setError(null);
    getAccount(playerId).then(setAccount).catch(failed);
  }, [playerId]);

  async function run(change: () => Promise<void>) {
    setBusy(true);
    setError(null);
    try {
      await change();
      setAccount(await getAccount(playerId));
      onChange();
    } catch (err) {
      failed(err);
    } finally {
      setBusy(false);
    }
  }

  function suspend() {
    const name = account!.username;
    if (
      !window.confirm(
        `Suspend ${name}?\n\nThey cannot use the vault, on this site or in their games, until you lift it. Their items and coins are kept.`,
      )
    ) {
      return;
    }
    void run(() => suspendAccount(playerId, reason));
  }

  return (
    <section className="panel">
      <h3>{account ? account.username : "Player"}</h3>
      <button type="button" onClick={onClose}>
        Close
      </button>
      {error && <p role="alert">{error}</p>}
      {!account && !error && <p>Loading…</p>}
      {account && (
        <>
          <p>
            {account.balance} coins. Joined {new Date(account.joinedAt).toLocaleDateString()}.
          </p>
          {account.suspension ? (
            <>
              <p className="notice">
                Suspended {when(account.suspension.at)}
                {account.suspension.reason && `: ${account.suspension.reason}`}
              </p>
              <button type="button" disabled={busy} onClick={() => run(() => liftSuspension(playerId))}>
                Lift suspension
              </button>
            </>
          ) : (
            <div className="row">
              <label>
                Reason <input value={reason} maxLength={200} onChange={(e) => setReason(e.target.value)} />
              </label>
              <button type="button" className="danger" disabled={busy} onClick={suspend}>
                Suspend
              </button>
            </div>
          )}

          <h4>Items</h4>
          {account.items.length === 0 ? (
            <p>Nothing in the vault.</p>
          ) : (
            <div className="table-scroll">
              <table>
                <thead>
                  <tr>
                    <th>Item</th>
                    <th>Quantity</th>
                    <th>Tier</th>
                    <th>From</th>
                    <th>State</th>
                  </tr>
                </thead>
                <tbody>
                  {account.items.map((item) => (
                    <tr key={item.id}>
                      <td>{spaceWords([item.material, item.subcategory].filter(Boolean).join(" "))}</td>
                      <td>{item.quantity}</td>
                      <td>{item.tier}</td>
                      <td>{gameName(item.originGame)}</td>
                      <td>{spaceWords(item.state)}</td>
                    </tr>
                  ))}
                </tbody>
              </table>
            </div>
          )}

          <h4>Coin history</h4>
          {account.transactions.length === 0 ? (
            <p>No trades yet.</p>
          ) : (
            <div className="table-scroll">
              <table>
                <thead>
                  <tr>
                    <th>When</th>
                    <th>What</th>
                    <th>Coins</th>
                    <th>Balance</th>
                  </tr>
                </thead>
                <tbody>
                  {account.transactions.map((trade, i) => (
                    <tr key={i}>
                      <td>{when(trade.at)}</td>
                      <td>{what(trade)}</td>
                      <td>{trade.amount}</td>
                      <td>{trade.balanceAfter}</td>
                    </tr>
                  ))}
                </tbody>
              </table>
            </div>
          )}

          <h4>Checkouts</h4>
          {account.sessions.length === 0 ? (
            <p>No checkouts yet.</p>
          ) : (
            <div className="table-scroll">
              <table>
                <thead>
                  <tr>
                    <th>Started</th>
                    <th>Ended</th>
                    <th>Game</th>
                    <th>Items</th>
                    <th>Status</th>
                  </tr>
                </thead>
                <tbody>
                  {account.sessions.map((session) => (
                    <tr key={session.id}>
                      <td>{when(session.startedAt)}</td>
                      <td>{session.status === "Abandoned" ? "given up" : when(session.endedAt)}</td>
                      <td>{gameName(session.gameId)}</td>
                      <td>{session.items}</td>
                      <td>{session.status}</td>
                    </tr>
                  ))}
                </tbody>
              </table>
            </div>
          )}
        </>
      )}
    </section>
  );
}
