import { useEffect, useState } from "react";
import { getAdminLog, type LogEntry } from "../../adminApi";

export default function LogPanel() {
  const [entries, setEntries] = useState<LogEntry[]>([]);
  const [loading, setLoading] = useState(true);
  const [loadError, setLoadError] = useState<string | null>(null);

  useEffect(() => {
    getAdminLog()
      .then(setEntries)
      .catch((err) => setLoadError(err instanceof Error ? err.message : "Failed to load the log"))
      .finally(() => setLoading(false));
  }, []);

  if (loading) return <p className="panel">Loading the log…</p>;
  if (loadError) return <p className="panel">{loadError}</p>;

  return (
    <section className="panel">
      <h3>Admin changes</h3>
      <p>The latest 200 changes made on this admin site, newest first.</p>
      {entries.length === 0 ? (
        <p>No changes yet.</p>
      ) : (
        <div className="table-scroll">
          <table className="log-table">
            <thead>
              <tr>
                <th>When</th>
                <th>Who</th>
                <th>What</th>
                <th>Details</th>
              </tr>
            </thead>
            <tbody>
              {entries.map((entry) => (
                <tr key={entry.id}>
                  <td>{new Date(entry.at).toLocaleString()}</td>
                  <td title={entry.adminDiscordId || entry.adminAccountId || undefined}>
                    {entry.adminUsername || entry.adminDiscordId || entry.adminAccountId}
                  </td>
                  <td>{entry.action}</td>
                  <td>{entry.detail}</td>
                </tr>
              ))}
            </tbody>
          </table>
        </div>
      )}
    </section>
  );
}
