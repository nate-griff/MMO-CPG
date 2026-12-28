import { useState } from "react";
import { linkDevice, unlinkAllGames } from "../api";

export default function LinkView() {
  const [code, setCode] = useState("");
  const [status, setStatus] = useState<string | null>(null);
  const [submitting, setSubmitting] = useState(false);

  async function handleUnlink() {
    if (!window.confirm("Unlink every game linked to your vault? Each one will need a new code.")) {
      return;
    }
    setSubmitting(true);
    setStatus(null);
    try {
      const count = await unlinkAllGames();
      setStatus(`Unlinked ${count} ${count === 1 ? "link" : "links"}.`);
    } catch (err) {
      setStatus(err instanceof Error ? err.message : "Unlink failed");
    } finally {
      setSubmitting(false);
    }
  }

  async function handleSubmit(e: React.FormEvent) {
    e.preventDefault();
    setSubmitting(true);
    setStatus(null);
    try {
      await linkDevice(code);
      setStatus("Device linked! Return to Minecraft.");
    } catch (err) {
      setStatus(err instanceof Error ? err.message : "Link failed");
    } finally {
      setSubmitting(false);
    }
  }

  return (
    <div>
      <h2>Link Device</h2>
      <p>Enter the code shown in the Minecraft mod.</p>
      <form onSubmit={handleSubmit}>
        <label htmlFor="link-code">Code</label>
        <input id="link-code" value={code} onChange={(e) => setCode(e.target.value)} />
        <button type="submit" disabled={submitting}>
          Link
        </button>
      </form>
      <p>Lost a computer, or shared its files? Unlinking makes every linked game ask for a new code.</p>
      <button type="button" onClick={handleUnlink} disabled={submitting}>
        Unlink all games
      </button>
      {status && <p>{status}</p>}
    </div>
  );
}
