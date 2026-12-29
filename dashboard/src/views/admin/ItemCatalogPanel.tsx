import { useEffect, useMemo, useState } from "react";
import { AdminEditConflictError, getGameItemMappings, putGameItemMappings, type GameItemMapping } from "../../adminApi";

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

type RowErrors = {
  nativeItemId?: string;
  category?: string;
  subcategory?: string;
  baseTier?: string;
  maxDurability?: string;
};

// validateRow covers issue #111's ask for this panel: non-empty required
// fields and numeric fields that are actually numeric and in a sane range,
// checked client-side before a PUT is sent rather than only after a round
// trip. baseTier's [1, 10] range mirrors the vault's own check (Phase 1's
// economy has exactly 10 tiers); maxDurability has no server-side range
// check of its own, but a non-positive value can't correspond to any real
// item, so it's rejected here as a sane-range check independent of that.
function validateRow(row: GameItemMapping): RowErrors {
  const errors: RowErrors = {};
  if (!row.nativeItemId.trim()) errors.nativeItemId = "Native item ID is required.";
  if (!row.category.trim()) errors.category = "Category is required.";
  if (!row.subcategory.trim()) errors.subcategory = "Subcategory is required.";
  if (!Number.isFinite(row.baseTier)) {
    errors.baseTier = "Base tier must be a number.";
  } else if (row.baseTier < 1 || row.baseTier > 10) {
    errors.baseTier = "Base tier must be between 1 and 10.";
  } else if (!Number.isInteger(row.baseTier)) {
    errors.baseTier = "Base tier must be a whole number.";
  }
  if (row.maxDurability != null && (!Number.isFinite(row.maxDurability) || row.maxDurability < 1)) {
    errors.maxDurability = "Max durability must be a positive number.";
  } else if (row.maxDurability != null && !Number.isInteger(row.maxDurability)) {
    errors.maxDurability = "Max durability must be a whole number.";
  }
  return errors;
}

// trimRow drops stray spaces around the text fields before a save. The vault
// matches these names exactly, so an untrimmed one maps to nothing.
function trimRow(row: GameItemMapping): GameItemMapping {
  return {
    ...row,
    nativeItemId: row.nativeItemId.trim(),
    category: row.category.trim(),
    subcategory: row.subcategory.trim(),
    material: row.material?.trim(),
    element: row.element?.trim(),
  };
}

export default function ItemCatalogPanel({ gameId }: { gameId: string }) {
  const [rows, setRows] = useState<GameItemMapping[]>([]);
  const [loading, setLoading] = useState(true);
  const [loadError, setLoadError] = useState<string | null>(null);
  const [status, setStatus] = useState<string | null>(null);
  const [saving, setSaving] = useState(false);
  // The version of the list these rows started from, sent back on save.
  const [etag, setEtag] = useState<string | null>(null);
  const [conflict, setConflict] = useState(false);
  const [rowErrors, setRowErrors] = useState<Record<number, RowErrors>>({});

  const categoryOptions = useMemo(
    () => Array.from(new Set(rows.map((r) => r.category))).filter(Boolean).sort(),
    [rows],
  );

  useEffect(() => {
    getGameItemMappings(gameId)
      .then((loaded) => {
        setRows(loaded.rows);
        setEtag(loaded.etag);
      })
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
    // Errors are keyed by position, so they'd now point at the wrong rows. The
    // next save checks every row again.
    setRowErrors({});
  }

  function addRow() {
    setRows((prev) => [...prev, emptyRow()]);
  }

  // Only offered after a conflict. It replaces the admin's unsaved edits, so it
  // never runs on its own: they stay on screen until the admin chooses this.
  async function handleReload() {
    setSaving(true);
    try {
      const loaded = await getGameItemMappings(gameId);
      setRows(loaded.rows);
      setEtag(loaded.etag);
      setRowErrors({});
      setConflict(false);
      setStatus("Loaded the latest item catalog.");
    } catch (err) {
      setStatus(err instanceof Error ? err.message : "Reload failed");
    } finally {
      setSaving(false);
    }
  }

  async function handleSave() {
    const nextRowErrors: Record<number, RowErrors> = {};
    rows.forEach((row, i) => {
      const errs = validateRow(row);
      if (Object.keys(errs).length > 0) nextRowErrors[i] = errs;
    });
    setRowErrors(nextRowErrors);
    if (Object.keys(nextRowErrors).length > 0) {
      setStatus("Fix the highlighted fields before saving.");
      return;
    }

    setSaving(true);
    setStatus(null);
    try {
      setEtag(await putGameItemMappings(gameId, rows.map(trimRow), etag));
      setConflict(false);
      setStatus("Item catalog saved.");
    } catch (err) {
      if (err instanceof AdminEditConflictError) setConflict(true);
      setStatus(err instanceof Error ? err.message : "Save failed");
    } finally {
      setSaving(false);
    }
  }

  if (loading) return <p className="panel">Loading item catalog…</p>;
  if (loadError) return <p className="panel">{loadError}</p>;

  return (
    <section className="panel">
      <h3>Item catalog</h3>
      <div className="table-scroll">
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
                  {rowErrors[i]?.nativeItemId && <div role="alert">{rowErrors[i]?.nativeItemId}</div>}
                </td>
                <td>
                  <input
                    aria-label={`catalog-category-${i}`}
                    list={CATEGORY_DATALIST_ID}
                    value={row.category}
                    onChange={(e) => updateRow(i, { category: e.target.value })}
                  />
                  {rowErrors[i]?.category && <div role="alert">{rowErrors[i]?.category}</div>}
                </td>
                <td>
                  <input
                    aria-label={`catalog-subcategory-${i}`}
                    value={row.subcategory}
                    onChange={(e) => updateRow(i, { subcategory: e.target.value })}
                  />
                  {rowErrors[i]?.subcategory && <div role="alert">{rowErrors[i]?.subcategory}</div>}
                </td>
                <td>
                  <input
                    aria-label={`catalog-baseTier-${i}`}
                    type="number"
                    value={row.baseTier}
                    onChange={(e) => updateRow(i, { baseTier: Number(e.target.value) })}
                  />
                  {rowErrors[i]?.baseTier && <div role="alert">{rowErrors[i]?.baseTier}</div>}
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
                  {rowErrors[i]?.maxDurability && <div role="alert">{rowErrors[i]?.maxDurability}</div>}
                </td>
                <td>
                  <button type="button" className="danger" onClick={() => removeRow(i)}>
                    Remove
                  </button>
                </td>
              </tr>
            ))}
          </tbody>
        </table>
      </div>
      <datalist id={CATEGORY_DATALIST_ID}>
        {categoryOptions.map((category) => (
          <option key={category} value={category} />
        ))}
      </datalist>
      <button type="button" onClick={addRow}>
        Add row
      </button>
      <button type="button" className="primary" onClick={handleSave} disabled={saving}>
        Save item catalog
      </button>
      {status && <p className="notice">{status}</p>}
      {conflict && (
        <button type="button" className="danger" onClick={handleReload} disabled={saving}>
          Discard my changes and reload
        </button>
      )}
    </section>
  );
}
