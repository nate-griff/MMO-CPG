import { useEffect, useState } from "react";
import { getGameItemMappings, putGameItemMappings, type GameItemMapping } from "../../adminApi";

function emptyRow(): GameItemMapping {
  return { nativeItemId: "", category: "", subcategory: "", baseTier: 1, material: "", element: "", maxDurability: null };
}

export default function ItemCatalogPanel({ gameId }: { gameId: string }) {
  const [rows, setRows] = useState<GameItemMapping[]>([]);
  const [loading, setLoading] = useState(true);
  const [loadError, setLoadError] = useState<string | null>(null);
  const [status, setStatus] = useState<string | null>(null);
  const [saving, setSaving] = useState(false);

  useEffect(() => {
    getGameItemMappings(gameId)
      .then(setRows)
      .catch((err) => setLoadError(err instanceof Error ? err.message : "Failed to load item catalog"))
      .finally(() => setLoading(false));
  }, [gameId]);

  function updateRow(index: number, patch: Partial<GameItemMapping>) {
    setRows((prev) => prev.map((row, i) => (i === index ? { ...row, ...patch } : row)));
  }

  function removeRow(index: number) {
    setRows((prev) => prev.filter((_, i) => i !== index));
  }

  function addRow() {
    setRows((prev) => [...prev, emptyRow()]);
  }

  async function handleSave() {
    setSaving(true);
    setStatus(null);
    try {
      await putGameItemMappings(gameId, rows);
      setStatus("Item catalog saved.");
    } catch (err) {
      setStatus(err instanceof Error ? err.message : "Save failed");
    } finally {
      setSaving(false);
    }
  }

  if (loading) return <p>Loading item catalog…</p>;
  if (loadError) return <p>{loadError}</p>;

  return (
    <section>
      <h3>Item catalog</h3>
      <table>
        <thead>
          <tr>
            <th>Native item ID</th>
            <th>Category</th>
            <th>Subcategory</th>
            <th>Base tier</th>
            <th>Material</th>
            <th>Element</th>
            <th>Max durability</th>
            <th />
          </tr>
        </thead>
        <tbody>
          {rows.map((row, i) => (
            <tr key={i}>
              <td>
                <input
                  aria-label={`catalog-nativeItemId-${i}`}
                  value={row.nativeItemId}
                  onChange={(e) => updateRow(i, { nativeItemId: e.target.value })}
                />
              </td>
              <td>
                <input
                  aria-label={`catalog-category-${i}`}
                  value={row.category}
                  onChange={(e) => updateRow(i, { category: e.target.value })}
                />
              </td>
              <td>
                <input
                  aria-label={`catalog-subcategory-${i}`}
                  value={row.subcategory}
                  onChange={(e) => updateRow(i, { subcategory: e.target.value })}
                />
              </td>
              <td>
                <input
                  aria-label={`catalog-baseTier-${i}`}
                  type="number"
                  value={row.baseTier}
                  onChange={(e) => updateRow(i, { baseTier: Number(e.target.value) })}
                />
              </td>
              <td>
                <input
                  aria-label={`catalog-material-${i}`}
                  value={row.material ?? ""}
                  onChange={(e) => updateRow(i, { material: e.target.value })}
                />
              </td>
              <td>
                <input
                  aria-label={`catalog-element-${i}`}
                  value={row.element ?? ""}
                  onChange={(e) => updateRow(i, { element: e.target.value })}
                />
              </td>
              <td>
                <input
                  aria-label={`catalog-maxDurability-${i}`}
                  type="number"
                  value={row.maxDurability ?? ""}
                  onChange={(e) =>
                    updateRow(i, { maxDurability: e.target.value === "" ? null : Number(e.target.value) })
                  }
                />
              </td>
              <td>
                <button type="button" onClick={() => removeRow(i)}>
                  Remove
                </button>
              </td>
            </tr>
          ))}
        </tbody>
      </table>
      <button type="button" onClick={addRow}>
        Add row
      </button>
      <button type="button" onClick={handleSave} disabled={saving}>
        Save item catalog
      </button>
      {status && <p>{status}</p>}
    </section>
  );
}
