import { useEffect, useState } from "react";
import {
  addGameServer,
  getGameServers,
  revokeGameServer,
  rotateGameServer,
  type GameServer,
} from "../../adminApi";

interface ShownSecret {
  serverName: string;
  secret: string;
}

function formatDate(value: string | undefined): string {
  return value ? new Date(value).toLocaleDateString() : "never";
}

export default function GameServersPanel() {
  const [servers, setServers] = useState<GameServer[]>([]);
  const [loading, setLoading] = useState(true);
  const [loadError, setLoadError] = useState<string | null>(null);
  const [name, setName] = useState("");
  const [gameId, setGameId] = useState("minecraft");
  const [shown, setShown] = useState<ShownSecret | null>(null);
  const [status, setStatus] = useState<string | null>(null);
  const [busy, setBusy] = useState(false);

  useEffect(() => {
    getGameServers()
      .then(setServers)
      .catch((err) => setLoadError(err instanceof Error ? err.message : "Failed to load servers"))
      .finally(() => setLoading(false));
  }, []);

  // run does one change at a time. Whatever it was, the last secret goes off
  // the screen first.
  async function run(change: () => Promise<void>) {
    setBusy(true);
    setStatus(null);
    setShown(null);
    try {
      await change();
    } catch (err) {
      setStatus(err instanceof Error ? err.message : "Request failed");
    } finally {
      setBusy(false);
    }
  }

  function handleAdd(e: React.FormEvent) {
    e.preventDefault();
    void run(async () => {
      const { secret } = await addGameServer(name, gameId);
      // Before the reload, which may fail: the vault never sends it again.
      setShown({ serverName: name, secret });
      setName("");
      setServers(await getGameServers());
    });
  }

  function handleRotate(server: GameServer) {
    if (
      !window.confirm(
        `Change the secret of ${server.name}?\n\nThe old one stops working at once, so the server needs the new one before it can reach the vault again. Players stay linked.`,
      )
    ) {
      return;
    }
    void run(async () => {
      const { secret } = await rotateGameServer(server.id);
      setShown({ serverName: server.name, secret });
    });
  }

  function handleRevoke(server: GameServer) {
    if (
      !window.confirm(
        `Revoke ${server.name}?\n\nIt loses access to the vault and every player who linked to it. This can't be undone.`,
      )
    ) {
      return;
    }
    void run(async () => {
      await revokeGameServer(server.id);
      setServers((prev) =>
        prev.map((other) => (other.id === server.id ? { ...other, revokedAt: new Date().toISOString() } : other)),
      );
      setStatus(`Revoked ${server.name}.`);
    });
  }

  async function handleCopy(secret: string) {
    try {
      await navigator.clipboard.writeText(secret);
      setStatus("Copied.");
    } catch {
      // Browsers only allow this over HTTPS or on localhost.
      setStatus("Could not copy. Select the secret and copy it by hand.");
    }
  }

  if (loading) return <p className="panel">Loading game servers…</p>;
  if (loadError) return <p className="panel">{loadError}</p>;

  return (
    <section className="panel">
      <h3>Game servers</h3>
      <p>
        A server added here can use the vault of every player who links to it, and the vault believes what it reports.
        Add only servers run by people you trust. Players see the name when they link.
      </p>
      <form className="row" onSubmit={handleAdd}>
        <label htmlFor="server-name">Server name</label>
        <input id="server-name" value={name} maxLength={64} required onChange={(e) => setName(e.target.value)} />
        <label htmlFor="server-game">Game id</label>
        <input id="server-game" value={gameId} maxLength={64} required onChange={(e) => setGameId(e.target.value)} />
        <button type="submit" className="primary" disabled={busy}>
          Add server
        </button>
      </form>
      {shown && (
        <div className="notice">
          <p>Secret for {shown.serverName}. Copy it now: it is not shown again.</p>
          <code>{shown.secret}</code>
          <button type="button" onClick={() => handleCopy(shown.secret)}>
            Copy secret
          </button>
        </div>
      )}
      {servers.length === 0 ? (
        <p>No game servers.</p>
      ) : (
        <div className="table-scroll">
          <table>
            <thead>
              <tr>
                <th>Name</th>
                <th>Game</th>
                <th>Added</th>
                <th>Last used</th>
                <th />
              </tr>
            </thead>
            <tbody>
              {servers.map((server) => (
                <tr key={server.id}>
                  <td title={server.id}>{server.name}</td>
                  <td>{server.gameId}</td>
                  <td>{formatDate(server.createdAt)}</td>
                  <td>{formatDate(server.lastUsedAt)}</td>
                  <td>
                    {server.revokedAt ? (
                      "Revoked"
                    ) : (
                      <>
                        <button type="button" disabled={busy} onClick={() => handleRotate(server)}>
                          Change secret
                        </button>
                        <button type="button" className="danger" disabled={busy} onClick={() => handleRevoke(server)}>
                          Revoke
                        </button>
                      </>
                    )}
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
