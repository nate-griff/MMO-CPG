import { useEffect, useState } from "react";
import {
  addPasskey,
  getSignInMethods,
  newRecoveryCodes,
  removePasskey,
  startDiscordLink,
  unlinkDiscord,
  type Passkey,
  type SignInMethods,
} from "../api";
import {
  enter,
  passkeysSupported,
  RECOVERED_KEY,
  signInWithPasskey,
  signInWithRecoveryCode,
  type SignInResult,
} from "../passkey";
import RecoveryCodes from "./RecoveryCodes";

function formatDate(value: string | null): string {
  return value ? new Date(value).toLocaleDateString() : "never";
}

/** How many codes were left, when this page was reached with one. */
function recoveredWith(): string | null {
  try {
    return sessionStorage.getItem(RECOVERED_KEY);
  } catch {
    return null;
  }
}

export default function AccountView() {
  const [methods, setMethods] = useState<SignInMethods | null>(null);
  const [loadError, setLoadError] = useState<string | null>(null);
  const [name, setName] = useState("");
  const [codes, setCodes] = useState<string[]>([]);
  const [status, setStatus] = useState<string | null>(null);
  const [busy, setBusy] = useState(false);
  const [code, setCode] = useState("");
  const [recovered, setRecovered] = useState(recoveredWith);

  async function load() {
    try {
      setMethods(await getSignInMethods());
      setLoadError(null);
    } catch (err) {
      setLoadError(err instanceof Error ? err.message : "Failed to load your sign-ins");
    }
  }

  useEffect(() => {
    void load();
  }, []);

  async function run(action: () => Promise<void>) {
    setBusy(true);
    setStatus(null);
    try {
      await action();
    } catch (err) {
      setStatus(err instanceof Error ? err.message : "Request failed");
      // The vault may have refused because the sign-in is no longer recent. A
      // failure here leaves the page as it was, with the first reason shown.
      await getSignInMethods().then(setMethods, () => {});
    } finally {
      setBusy(false);
    }
  }

  function handleAdd(e: React.FormEvent) {
    e.preventDefault();
    void run(async () => {
      const made = await addPasskey(name.trim());
      if (made.length > 0) setCodes(made);
      setName("");
      setStatus("Passkey added.");
      setRecovered(null);
      try {
        sessionStorage.removeItem(RECOVERED_KEY);
      } catch {
        // Nothing was stored.
      }
      await load();
    });
  }

  function handleRemove(passkey: Passkey) {
    if (!window.confirm(`Remove the passkey "${passkey.name}"? Your other browsers will be signed out.`)) return;
    void run(async () => {
      await removePasskey(passkey.id);
      setStatus(`Removed ${passkey.name}.`);
      await load();
    });
  }

  function handleUnlink() {
    const question =
      "Unlink Discord? You'll sign in with a passkey or a recovery code. Your name stays, and your other browsers will be signed out.";
    if (!window.confirm(question)) return;
    void run(async () => {
      await unlinkDiscord();
      setStatus("Discord unlinked.");
      await load();
    });
  }

  function signInAgain(how: () => Promise<SignInResult>) {
    void run(async () => {
      const result = await how();
      if (!result.signedIn) throw new Error("That account can't sign in yet, so nothing has changed.");
      enter(result);
    });
  }

  function handleNewCodes() {
    if (methods!.recoveryCodesLeft > 0 && !window.confirm("Make new recovery codes? The old ones stop working.")) return;
    void run(async () => {
      setCodes(await newRecoveryCodes());
      await load();
    });
  }

  if (loadError) return <p>{loadError}</p>;
  if (!methods) return <p>Loading your sign-ins…</p>;

  return (
    <div>
      <h2>Account</h2>
      {recovered !== null && (
        <p className="notice">
          You signed in with a recovery code, and have {recovered} left. Add a new passkey below, and remove any you
          lost.
        </p>
      )}
      {status && (
        <p role="status" className="notice">
          {status}
        </p>
      )}
      {codes.length > 0 && <RecoveryCodes codes={codes} />}
      {!methods.recentSignIn && (
        <div className="notice">
          <p>To change how you sign in or make new codes, sign in again first.</p>
          <div className="row">
            {methods.discord && (
              <a className="button" href="/auth/discord/login">
                Sign in with Discord
              </a>
            )}
            {methods.passkeys.length > 0 && passkeysSupported() && (
              <button type="button" disabled={busy} onClick={() => signInAgain(signInWithPasskey)}>
                Sign in with a passkey
              </button>
            )}
          </div>
          {methods.recoveryCodesLeft > 0 && (
            <form
              className="row"
              onSubmit={(e) => {
                e.preventDefault();
                signInAgain(() => signInWithRecoveryCode(code));
              }}
            >
              <label htmlFor="again-code">Recovery code</label>
              <input id="again-code" value={code} required autoComplete="off" onChange={(e) => setCode(e.target.value)} />
              <button type="submit" disabled={busy}>
                Sign in with a recovery code
              </button>
            </form>
          )}
        </div>
      )}

      <h3>Discord</h3>
      {methods.discord ? (
        <>
          <p>
            You can sign in with Discord.
            {methods.passkeys.length === 0 && " To unlink it, add a passkey first."}
          </p>
          {methods.passkeys.length > 0 && (
            <button type="button" className="danger" disabled={busy || !methods.recentSignIn} onClick={handleUnlink}>
              Unlink Discord
            </button>
          )}
        </>
      ) : (
        <>
          <p>Add Discord to sign in with it too. Your name here becomes your Discord name.</p>
          <button
            type="button"
            disabled={busy || !methods.recentSignIn}
            onClick={() => run(async () => window.location.assign(await startDiscordLink()))}
          >
            Add Discord
          </button>
        </>
      )}

      <h3>Passkeys</h3>
      {methods.passkeys.length === 0 ? (
        <p>No passkeys yet.</p>
      ) : (
        <div className="table-scroll">
          <table>
            <thead>
              <tr>
                <th>Name</th>
                <th>Added</th>
                <th>Last used</th>
                <th />
              </tr>
            </thead>
            <tbody>
              {methods.passkeys.map((passkey) => (
                <tr key={passkey.id}>
                  <td>{passkey.name}</td>
                  <td>{formatDate(passkey.createdAt)}</td>
                  <td>{formatDate(passkey.lastUsedAt)}</td>
                  <td>
                    <button
                      type="button"
                      className="danger"
                      disabled={busy || !methods.recentSignIn}
                      aria-label={`Remove ${passkey.name}`}
                      onClick={() => handleRemove(passkey)}
                    >
                      Remove
                    </button>
                  </td>
                </tr>
              ))}
            </tbody>
          </table>
        </div>
      )}
      {passkeysSupported() ? (
        <form className="row" onSubmit={handleAdd}>
          <label htmlFor="passkey-name">Name</label>
          <input
            id="passkey-name"
            value={name}
            maxLength={64}
            placeholder="Laptop"
            onChange={(e) => setName(e.target.value)}
          />
          <button type="submit" className="primary" disabled={busy || !methods.recentSignIn}>
            Add a passkey
          </button>
        </form>
      ) : (
        <p>This browser does not support passkeys.</p>
      )}

      <h3>Recovery codes</h3>
      <p>{methods.recoveryCodesLeft} unused codes. Each one signs you in once without a passkey.</p>
      <button type="button" disabled={busy || !methods.recentSignIn} onClick={handleNewCodes}>
        Make new codes
      </button>
    </div>
  );
}
