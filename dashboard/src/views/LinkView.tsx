import { useEffect, useState } from "react";
import {
  getServerLinks,
  linkDevice,
  previewLink,
  removeServerLink,
  unlinkAllGames,
  type LinkPreview,
  type ServerLink,
} from "../api";
import { gameName } from "../games";

// PendingLink is a code together with what the vault said it approves, so that
// the second press can only approve what the page showed.
interface PendingLink {
  code: string;
  preview: LinkPreview;
}

function message(err: unknown, fallback: string): string {
  return err instanceof Error ? err.message : fallback;
}

export default function LinkView() {
  const [code, setCode] = useState("");
  const [pending, setPending] = useState<PendingLink | null>(null);
  const [servers, setServers] = useState<ServerLink[]>([]);
  const [serversError, setServersError] = useState<string | null>(null);
  const [status, setStatus] = useState<string | null>(null);
  const [submitting, setSubmitting] = useState(false);

  async function loadServers() {
    try {
      setServers(await getServerLinks());
      setServersError(null);
    } catch (err) {
      setServersError(message(err, "Failed to load linked servers"));
    }
  }

  useEffect(() => {
    void loadServers();
  }, []);

  async function run(action: () => Promise<void>, fallback: string) {
    setSubmitting(true);
    setStatus(null);
    try {
      await action();
    } catch (err) {
      setStatus(message(err, fallback));
    } finally {
      setSubmitting(false);
    }
  }

  function handleCheck(e: React.FormEvent) {
    e.preventDefault();
    const entered = code.trim();
    void run(async () => {
      setPending({ code: entered, preview: await previewLink(entered) });
    }, "Could not check the code");
  }

  function handleConfirm({ code: approved, preview }: PendingLink) {
    void run(async () => {
      // A refused code is spent or expired, so either way it needs a new one.
      setPending(null);
      await linkDevice(approved, preview);
      setCode("");
      if (preview.kind === "server") {
        setStatus(`Linked to ${preview.serverName}. Return to the game.`);
        await loadServers();
      } else {
        setStatus(`Device linked! Return to ${gameName(preview.gameId)}.`);
      }
    }, "Link failed");
  }

  function handleRemove(server: ServerLink) {
    if (!window.confirm(`Remove ${server.serverName}? It will no longer be able to use your vault.`)) return;
    void run(async () => {
      await removeServerLink(server.serverId);
      setServers((prev) => prev.filter((other) => other.serverId !== server.serverId));
      setStatus(`Removed ${server.serverName}.`);
    }, "Remove failed");
  }

  function handleUnlinkAll() {
    if (
      !window.confirm("Unlink every game and game server linked to your vault? Each one will need a new code.")
    ) {
      return;
    }
    void run(async () => {
      const count = await unlinkAllGames();
      setStatus(`Unlinked ${count} ${count === 1 ? "link" : "links"}.`);
      await loadServers();
    }, "Unlink failed");
  }

  return (
    <div>
      <h2>Link Device</h2>
      {pending ? (
        <div>
          {pending.preview.kind === "server" ? (
            <>
              <p>
                Link the server <strong>{pending.preview.serverName}</strong> to your vault, for the{" "}
                {gameName(pending.preview.gameId)} player <strong>{pending.preview.subjectName}</strong>?
              </p>
              <p>This server will be able to use your vault, even while you are offline.</p>
              <p>If that is not your name in the game, or someone else sent you this code, cancel.</p>
            </>
          ) : (
            <>
              <p>Link a {gameName(pending.preview.gameId)} game to your vault?</p>
              <p>
                Whoever is playing it will be able to use your vault. If you did not get this code from your own game,
                cancel.
              </p>
            </>
          )}
          <button type="button" className="primary" onClick={() => handleConfirm(pending)} disabled={submitting}>
            Confirm link
          </button>
          <button type="button" onClick={() => setPending(null)} disabled={submitting}>
            Cancel
          </button>
        </div>
      ) : (
        <>
          <p>Enter the code shown in the game.</p>
          <form className="row" onSubmit={handleCheck}>
            <label htmlFor="link-code">Code</label>
            <input id="link-code" value={code} onChange={(e) => setCode(e.target.value)} />
            <button type="submit" className="primary" disabled={submitting}>
              Link
            </button>
          </form>
        </>
      )}
      {status && <p className="notice">{status}</p>}

      <h3>Linked servers</h3>
      {serversError ? (
        <p>{serversError}</p>
      ) : servers.length === 0 ? (
        <p>No game servers can use your vault.</p>
      ) : (
        <div className="table-scroll">
          <table>
            <thead>
              <tr>
                <th>Server</th>
                <th>Game</th>
                <th>Player</th>
                <th>Last used</th>
                <th />
              </tr>
            </thead>
            <tbody>
              {servers.map((server) => (
                <tr key={server.serverId}>
                  <td>{server.serverName}</td>
                  <td>{gameName(server.gameId)}</td>
                  <td title={server.subjectId}>{server.subjectName}</td>
                  <td>{server.lastUsedAt ? new Date(server.lastUsedAt).toLocaleDateString() : "never"}</td>
                  <td>
                    <button type="button" className="danger" disabled={submitting} onClick={() => handleRemove(server)}>
                      Remove
                    </button>
                  </td>
                </tr>
              ))}
            </tbody>
          </table>
        </div>
      )}

      <p>
        Lost a computer, or shared its files? Unlinking makes every linked game and server ask for a new code.
      </p>
      <button type="button" className="danger" onClick={handleUnlinkAll} disabled={submitting}>
        Unlink all games
      </button>
    </div>
  );
}
