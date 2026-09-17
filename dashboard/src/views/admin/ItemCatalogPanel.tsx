import { useEffect, useMemo, useState } from "react";
import { getGameItemMappings, putGameItemMappings, type GameItemMapping } from "../../adminApi";

// CATEGORY_DATALIST_ID is the id shared between the category <input>s and
// the <datalist> that suggests known values -- there's no backend enum to
// validate categories against (see the #84 follow-up scoping note: the
// authoritative set lives in import_rules, which has no admin API yet), so
// this only offers the distinct category values already present in the
// currently-loaded catalog as suggestions while still allowing free text,
// e.g. for a genuinely new category on a new kind of item.
const CATEGORY_DATALIST_ID = "catalog-category-options";

function emptyRow(): GameItemMapping {
  return { nativeItemId: "", category: "", subcategory: "", baseTier: 1, material: "", element: "", maxDurability: null };
}

export default function ItemCatalogPanel({ gameId }: { gameId: string }) {
  const [rows, setRows] = useState<GameItemMapping[]>([]);
  const [loading, setLoading] = useState(true);
  const [loadError, setLoadError] = useState<string | null>(null);
  const [status, setStatus] = useState<string | null>(null);
  const [saving, setSaving] = useState(false);

  const categoryOptions = useMemo(
    () => Array.from(new Set(rows.map((r) => r.category))).filter(Boolean).sort(),
    [rows],
  );

  useEffect(() => {
    getGameItemMappings(gameId)
      .then(setRows)
      .catch((err) => setLoadError(err instanceof Error ? err.message : "Failed to load item catalog"))
      .finally(() => setLoading(false));
  }, [gameId]);

  function updateRow(index: number, patch: Partial<GameItemMapping>) {
    setRows((prev) => prev.map((row, i) => (i === index ? { ...row, ...patch } : row)));
  }

  // Removing a row here only edits local state -- putGameItemMappings (the
  // Save button) is a full-replace PUT with no per-item undo, so a misclick
  // here followed by an unrelated Save silently drops the mapping
  // server-side with no way back. Confirm before it takes effect.
  function removeRow(index: number) {
    if (!window.confirm("Remove this item mapping? This won't take effect until you save.")) return;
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
            <th title="Optional. Not used by the Minecraft adapter -- reserved for a possible future game with elemental item types.">
              Element
            </th>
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
                  list={CATEGORY_DATALIST_ID}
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
      <datalist id={CATEGORY_DATALIST_ID}>
        {categoryOptions.map((category) => (
          <option key={category} value={category} />
        ))}
      </datalist>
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
