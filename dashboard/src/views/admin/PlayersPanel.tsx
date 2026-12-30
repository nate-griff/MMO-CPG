import { useEffect, useState } from "react";
import {
  addPlayer,
  dismissAccessRequest,
  getPlayers,
  removePlayer,
  type AllowedPlayer,
  type PlayerLink,
  type PlayerList,
} from "../../adminApi";
import { gameName } from "../../games";
import AccountPanel from "./AccountPanel";

function formatDate(value: string | null): string {
  return value ? new Date(value).toLocaleDateString() : "never";
}

/** The Discord name, or the ID of someone who has not signed in yet. */
function displayName(person: { discordId: string; username: string | null }): string {
  return person.username || person.discordId;
}

function Person({ username, avatarUrl }: { username: string | null; avatarUrl: string | null }) {
  return (
    <span className="player-name">
      {avatarUrl?.startsWith("https://") && (
        <img src={avatarUrl} alt="" width={32} height={32} loading="lazy" referrerPolicy="no-referrer" />
      )}
      {username || "Not signed in yet"}
    </span>
  );
}

function LinkedGame({ link }: { link: PlayerLink }) {
  return (
    <li>
      <div>
        {gameName(link.gameId)},{" "}
        {link.kind === "server" ? `server ${link.serverName || "with no name"}` : "mod on the player's computer"}
      </div>
      <div>Name reported by the game: {link.subjectName || "not reported"}</div>
      <div>ID reported by the game: {link.subjectId || "not reported"}</div>
      <div>
        Linked {formatDate(link.createdAt)}, last used {formatDate(link.lastUsedAt)}
      </div>
    </li>
  );
}

export default function PlayersPanel() {
  const [list, setList] = useState<PlayerList | null>(null);
  const [loading, setLoading] = useState(true);
  const [loadError, setLoadError] = useState<string | null>(null);
  const [newId, setNewId] = useState("");
  const [status, setStatus] = useState<string | null>(null);
  const [busy, setBusy] = useState(false);
  const [looking, setLooking] = useState<string | null>(null);

  useEffect(() => {
    getPlayers()
      .then(setList)
      .catch((err) => setLoadError(err instanceof Error ? err.message : "Failed to load players"))
      .finally(() => setLoading(false));
  }, []);

  // run does one change at a time, then reloads the list. A failed reload must
  // not read as a failed change.
  async function run(change: () => Promise<void>, done: string) {
    setBusy(true);
    setStatus(null);
    try {
      await change();
      try {
        setList(await getPlayers());
        setStatus(done);
      } catch {
        setStatus(`${done} The list couldn't be reloaded. Reload the page to see it.`);
      }
    } catch (err) {
      setStatus(err instanceof Error ? err.message : "Request failed");
    } finally {
      setBusy(false);
    }
  }

  function handleAdd(e: React.FormEvent) {
    e.preventDefault();
    const discordId = newId.trim();
    if (!/^[0-9]+$/.test(discordId)) {
      setStatus("A Discord ID is digits only. A Discord name does not work here.");
      return;
    }
    void run(async () => {
      await addPlayer(discordId);
      setNewId("");
    }, `Added ${discordId}.`);
  }

  function handleRemove(player: AllowedPlayer) {
    if (
      !window.confirm(
        `Remove ${displayName(player)}?\n\nThey lose access to the vault at once, on this site and in their games. Their items and coins are kept. If you add them again, they may need to link their games again.`,
      )
    ) {
      return;
    }
    void run(() => removePlayer(player.discordId), `Removed ${displayName(player)}.`);
  }

  if (loading) return <p className="panel">Loading players…</p>;
  if (loadError) return <p className="panel">{loadError}</p>;
  if (!list) return <p className="panel">This vault has no player list. Anyone with a Discord account can sign in to it.</p>;

  return (
    <>
      {looking && (
        <AccountPanel
          key={looking}
          playerId={looking}
          onClose={() => setLooking(null)}
          onChange={() => void getPlayers().then(setList)}
        />
      )}
      <section className="panel">
        <h3>Waiting for approval</h3>
        <p>These people signed in with Discord and are not on the list. Once approved, they sign in again.</p>
        {list.requests.length === 0 ? (
          <p>No waiting requests.</p>
        ) : (
          <div className="table-scroll">
            <table className="players-table">
              <thead>
                <tr>
                  <th>Discord name</th>
                  <th>Discord ID</th>
                  <th>Asked</th>
                  <th>Last tried</th>
                  <th />
                </tr>
              </thead>
              <tbody>
                {list.requests.map((request) => (
                  <tr key={request.discordId}>
                    <td>
                      <Person {...request} />
                    </td>
                    <td>{request.discordId}</td>
                    <td>{formatDate(request.requestedAt)}</td>
                    <td>{formatDate(request.lastAttemptAt)}</td>
                    <td>
                      <button
                        type="button"
                        className="primary"
                        disabled={busy}
                        aria-label={`Approve ${displayName(request)}`}
                        onClick={() => run(() => addPlayer(request.discordId), `Approved ${displayName(request)}.`)}
                      >
                        Approve
                      </button>
                      <button
                        type="button"
                        disabled={busy}
                        aria-label={`Dismiss ${displayName(request)}`}
                        onClick={() =>
                          run(() => dismissAccessRequest(request.discordId), `Dismissed ${displayName(request)}.`)
                        }
                      >
                        Dismiss
                      </button>
                    </td>
                  </tr>
                ))}
              </tbody>
            </table>
          </div>
        )}

        <h3>Allowed players</h3>
        <p>
          In-game names and IDs are what the game reported when it was linked. The vault does not check them, so don't
          rely on them to tell who someone is.
        </p>
        <form className="row" onSubmit={handleAdd}>
          <label htmlFor="player-discord-id">Discord ID</label>
          <input
            id="player-discord-id"
            value={newId}
            inputMode="numeric"
            autoComplete="off"
            required
            onChange={(e) => setNewId(e.target.value)}
          />
          <button type="submit" className="primary" disabled={busy}>
            Add player
          </button>
        </form>
        {status && (
          <p role="status" className="notice">
            {status}
          </p>
        )}
        {list.players.length === 0 ? (
          <p>No allowed players.</p>
        ) : (
          <div className="table-scroll">
            <table className="players-table">
              <thead>
                <tr>
                  <th>Discord name</th>
                  <th>Discord ID</th>
                  <th>Added</th>
                  <th>Linked games</th>
                  <th />
                </tr>
              </thead>
              <tbody>
                {list.players.map((player) => (
                  <tr key={player.discordId}>
                    <td>
                      <Person {...player} />
                      {player.suspended && <div>Suspended</div>}
                    </td>
                    <td>{player.discordId}</td>
                    <td>{formatDate(player.addedAt)}</td>
                    <td>
                      {player.links.length === 0 ? (
                        "None"
                      ) : (
                        <ul className="player-links">
                          {player.links.map((link, index) => (
                            <LinkedGame key={index} link={link} />
                          ))}
                        </ul>
                      )}
                    </td>
                    <td>
                      {player.playerId && (
                        <button type="button" aria-label={`Look at ${displayName(player)}`} onClick={() => setLooking(player.playerId!)}>
                          Look
                        </button>
                      )}
                      {player.admin ? (
                        "Admin"
                      ) : (
                        <button
                          type="button"
                          className="danger"
                          disabled={busy}
                          aria-label={`Remove ${displayName(player)}`}
                          onClick={() => handleRemove(player)}
                        >
                          Remove
                        </button>
                      )}
                    </td>
                  </tr>
                ))}
              </tbody>
            </table>
          </div>
        )}
      </section>
    </>
  );
}
