import { useState } from "react";
import { RECOVERED_KEY } from "../passkey";

/** Ends this browser's session on this site, on the vault too, and shows the sign-in page. */
export default function LogOutButton() {
  const [busy, setBusy] = useState(false);
  const [failed, setFailed] = useState(false);

  async function logOut() {
    setBusy(true);
    setFailed(false);
    const ended = await fetch("/auth/logout", { method: "POST", credentials: "include" }).then(
      (res) => res.ok,
      () => false,
    );
    if (!ended) {
      setFailed(true);
      setBusy(false);
      return;
    }
    try {
      sessionStorage.removeItem(RECOVERED_KEY);
    } catch {
      // Nothing was stored.
    }
    window.location.reload();
  }

  return (
    <span className="logout">
      {failed && <span role="alert">Couldn't log out. Try again.</span>}
      <button type="button" disabled={busy} onClick={logOut}>
        Log out
      </button>
    </span>
  );
}
