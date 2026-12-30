import { useState } from "react";
import {
  createAccount,
  passkeysSupported,
  signInWithPasskey,
  signInWithRecoveryCode,
  type SignInResult,
} from "../passkey";
import RecoveryCodes from "./RecoveryCodes";

/** Read by the Account tab after a sign-in with a recovery code. */
export const RECOVERED_KEY = "mmo-cpg:recovered";

function enter(result: SignInResult) {
  if (result.signedIn && result.recoveryCodesLeft !== undefined) {
    try {
      sessionStorage.setItem(RECOVERED_KEY, String(result.recoveryCodesLeft));
      // Where a new passkey is added.
      localStorage.setItem("mmo-cpg:view", "account");
    } catch {
      // No storage: they land on the usual view.
    }
  }
  window.location.reload();
}

/** The signed-out page. Accounts are made on the player site only. */
export default function SignIn({ title, canCreate = false }: { title: string; canCreate?: boolean }) {
  const [form, setForm] = useState<"recovery" | "create" | null>(null);
  const [value, setValue] = useState("");
  const [error, setError] = useState<string | null>(null);
  const [busy, setBusy] = useState(false);
  const [waiting, setWaiting] = useState<string | null>(null);
  const [codes, setCodes] = useState<string[]>([]);

  async function run(action: () => Promise<void>) {
    setBusy(true);
    setError(null);
    try {
      await action();
    } catch (err) {
      setError(err instanceof Error ? err.message : "Something went wrong");
    } finally {
      setBusy(false);
    }
  }

  async function signIn(action: () => Promise<SignInResult>) {
    const result = await action();
    if (result.signedIn) enter(result);
    else setWaiting(result.accountId);
  }

  function handleSubmit(e: React.FormEvent) {
    e.preventDefault();
    void run(async () => {
      if (form === "recovery") return signIn(() => signInWithRecoveryCode(value));
      const made = await createAccount(value.trim());
      setCodes(made.recoveryCodes);
      setWaiting(made.accountId);
    });
  }

  function show(next: "recovery" | "create") {
    setForm(next);
    setValue("");
    setError(null);
  }

  if (waiting) {
    return (
      <main className="signin">
        <h1>{title}</h1>
        <p role="status">
          Waiting for approval. Ask the person who runs this vault to approve account <code>{waiting}</code>, then sign
          in.
        </p>
        {codes.length > 0 && <RecoveryCodes codes={codes} />}
        <button type="button" onClick={() => window.location.reload()}>
          Back to sign in
        </button>
      </main>
    );
  }

  return (
    <main className="signin">
      <h1>{title}</h1>
      <div className="signin-options">
        <a className="button" href="/auth/discord/login">
          Log in with Discord
        </a>
        {passkeysSupported() && (
          <button type="button" disabled={busy} onClick={() => run(() => signIn(signInWithPasskey))}>
            Sign in with a passkey
          </button>
        )}
        <button type="button" disabled={busy} onClick={() => show("recovery")}>
          Use a recovery code
        </button>
        {canCreate && passkeysSupported() && (
          <button type="button" disabled={busy} onClick={() => show("create")}>
            Create an account with a passkey
          </button>
        )}
      </div>
      {form && (
        <form className="row" onSubmit={handleSubmit}>
          <label htmlFor="signin-value">{form === "recovery" ? "Recovery code" : "Your name"}</label>
          <input
            id="signin-value"
            value={value}
            required
            maxLength={64}
            autoComplete="off"
            onChange={(e) => setValue(e.target.value)}
          />
          <button type="submit" className="primary" disabled={busy}>
            {form === "recovery" ? "Sign in" : "Create account"}
          </button>
        </form>
      )}
      {error && (
        <p role="alert" className="notice">
          {error}
        </p>
      )}
    </main>
  );
}
