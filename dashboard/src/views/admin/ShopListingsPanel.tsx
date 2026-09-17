import { useEffect, useState } from "react";
import { getAdminShopListings, putAdminShopListings } from "../../adminApi";
import type { ShopListing } from "../../api";

function emptyRow(): ShopListing {
  return { category: "", subcategory: "", sellPrice: 0, buyPrice: 0 };
}

type RowErrors = {
  category?: string;
  subcategory?: string;
  sellPrice?: string;
  buyPrice?: string;
};

// validateRow covers issue #111's ask for this panel: non-empty required
// fields and numeric fields that are actually numeric and in a sane range,
// checked client-side before a PUT is sent. The non-negativity range mirrors
// adminshop.go's Replace (which itself mirrors the migration's
// CHECK (sell_price >= 0) / CHECK (buy_price >= 0)); the buyPrice > sellPrice
// cross-field rule is deliberately left to the server's own existing check
// rather than duplicated here, since it's a business invariant rather than a
// single-field range and the vault's error message for it is already
// surfaced verbatim by every panel's existing error handling.
function validateRow(row: ShopListing): RowErrors {
  const errors: RowErrors = {};
  if (!row.category.trim()) errors.category = "Category is required.";
  if (!row.subcategory.trim()) errors.subcategory = "Subcategory is required.";
  if (!Number.isFinite(row.sellPrice) || row.sellPrice < 0) errors.sellPrice = "Sell price must be zero or greater.";
  if (!Number.isFinite(row.buyPrice) || row.buyPrice < 0) errors.buyPrice = "Buy price must be zero or greater.";
  return errors;
}

export default function ShopListingsPanel({ gameId }: { gameId: string }) {
  const [rows, setRows] = useState<ShopListing[]>([]);
  const [loading, setLoading] = useState(true);
  const [loadError, setLoadError] = useState<string | null>(null);
  const [status, setStatus] = useState<string | null>(null);
  const [saving, setSaving] = useState(false);
  const [rowErrors, setRowErrors] = useState<Record<number, RowErrors>>({});

  useEffect(() => {
    getAdminShopListings(gameId)
      .then(setRows)
      .catch((err) => setLoadError(err instanceof Error ? err.message : "Failed to load shop listings"))
      .finally(() => setLoading(false));
  }, [gameId]);

  function updateRow(index: number, patch: Partial<ShopListing>) {
    setRows((prev) => prev.map((row, i) => (i === index ? { ...row, ...patch } : row)));
  }

  // Removing a row here only edits local state -- putAdminShopListings (the
  // Save button) is a full-replace PUT with no per-item undo, so a misclick
  // here followed by an unrelated Save silently drops the listing
  // server-side with no way back. Confirm before it takes effect.
  function removeRow(index: number) {
    if (!window.confirm("Remove this shop listing? This won't take effect until you save.")) return;
    setRows((prev) => prev.filter((_, i) => i !== index));
  }

  function addRow() {
    setRows((prev) => [...prev, emptyRow()]);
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
      await putAdminShopListings(gameId, rows);
      setStatus("Shop listings saved.");
    } catch (err) {
      // The vault 400s with a plain-text message (e.g. "buyPrice must
      // exceed sellPrice for every listing") when any row fails
      // validation -- surfaced as-is, same pattern as the economy panel.
      setStatus(err instanceof Error ? err.message : "Save failed");
    } finally {
      setSaving(false);
    }
  }

  if (loading) return <p>Loading shop listings…</p>;
  if (loadError) return <p>{loadError}</p>;

  return (
    <section>
      <h3>Shop listings</h3>
      <table>
        <thead>
          <tr>
            <th>Category</th>
            <th>Subcategory</th>
            <th>Sell price</th>
            <th>Buy price</th>
            <th />
          </tr>
        </thead>
        <tbody>
          {rows.map((row, i) => (
            <tr key={i}>
              <td>
                <input
                  aria-label={`shop-category-${i}`}
                  value={row.category}
                  onChange={(e) => updateRow(i, { category: e.target.value })}
                />
                {rowErrors[i]?.category && <div role="alert">{rowErrors[i]?.category}</div>}
              </td>
              <td>
                <input
                  aria-label={`shop-subcategory-${i}`}
                  value={row.subcategory}
                  onChange={(e) => updateRow(i, { subcategory: e.target.value })}
                />
                {rowErrors[i]?.subcategory && <div role="alert">{rowErrors[i]?.subcategory}</div>}
              </td>
              <td>
                <input
                  aria-label={`shop-sellPrice-${i}`}
                  type="number"
                  value={row.sellPrice}
                  onChange={(e) => updateRow(i, { sellPrice: Number(e.target.value) })}
                />
                {rowErrors[i]?.sellPrice && <div role="alert">{rowErrors[i]?.sellPrice}</div>}
              </td>
              <td>
                <input
                  aria-label={`shop-buyPrice-${i}`}
                  type="number"
                  value={row.buyPrice}
                  onChange={(e) => updateRow(i, { buyPrice: Number(e.target.value) })}
                />
                {rowErrors[i]?.buyPrice && <div role="alert">{rowErrors[i]?.buyPrice}</div>}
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
        Save shop listings
      </button>
      {status && <p>{status}</p>}
    </section>
  );
}
