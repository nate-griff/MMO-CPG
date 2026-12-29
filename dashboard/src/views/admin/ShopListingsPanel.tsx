import { useEffect, useState } from "react";
import { AdminEditConflictError, getAdminShopListings, putAdminShopListings } from "../../adminApi";
import type { ShopListing } from "../../api";

// RawRow tracks sellPrice/buyPrice as the raw text of their <input>s rather
// than parsed numbers. This mirrors EconomyConfigPanel.tsx's RawValues fix
// for the same bug class: `Number("")` is `0` in JavaScript, so storing a
// parsed number directly can't tell "the admin cleared this field" apart
// from "the admin typed 0" -- a cleared field would silently pass the
// existing `>= 0` range check and submit a real 0 to the server. Parsing
// only happens in validateRow, at Save time, once an empty trimmed string
// has already been rejected as "required".
type RawRow = {
  category: string;
  subcategory: string;
  sellPrice: string;
  buyPrice: string;
};

function emptyRow(): RawRow {
  return { category: "", subcategory: "", sellPrice: "0", buyPrice: "0" };
}

function toRawRow(row: ShopListing): RawRow {
  return {
    category: row.category,
    subcategory: row.subcategory,
    sellPrice: String(row.sellPrice),
    buyPrice: String(row.buyPrice),
  };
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
// the vault's own check (which itself mirrors the migration's
// CHECK (sell_price >= 0) / CHECK (buy_price >= 0)); the buyPrice > sellPrice
// cross-field rule is deliberately left to the server's own existing check
// rather than duplicated here, since it's a business invariant rather than a
// single-field range and the vault's error message for it is already
// surfaced verbatim by every panel's existing error handling.
//
// sellPrice/buyPrice are parsed from raw text here rather than upfront (see
// RawRow above), so a cleared field is caught as "required" instead of
// silently coercing to a submitted 0.
function validateRow(row: RawRow): { values: ShopListing | null; errors: RowErrors } {
  const errors: RowErrors = {};
  if (!row.category.trim()) errors.category = "Category is required.";
  if (!row.subcategory.trim()) errors.subcategory = "Subcategory is required.";

  let sellPrice: number | undefined;
  const sellText = row.sellPrice.trim();
  if (sellText === "") {
    errors.sellPrice = "Sell price is required.";
  } else {
    const n = Number(sellText);
    if (!Number.isFinite(n)) errors.sellPrice = "Sell price must be a number.";
    else if (n < 0) errors.sellPrice = "Sell price must be zero or greater.";
    else if (!Number.isInteger(n)) errors.sellPrice = "Sell price must be a whole number.";
    else sellPrice = n;
  }

  let buyPrice: number | undefined;
  const buyText = row.buyPrice.trim();
  if (buyText === "") {
    errors.buyPrice = "Buy price is required.";
  } else {
    const n = Number(buyText);
    if (!Number.isFinite(n)) errors.buyPrice = "Buy price must be a number.";
    else if (n < 0) errors.buyPrice = "Buy price must be zero or greater.";
    else if (!Number.isInteger(n)) errors.buyPrice = "Buy price must be a whole number.";
    else buyPrice = n;
  }

  if (Object.keys(errors).length > 0) return { values: null, errors };
  return {
    // Trimmed because the vault matches these names exactly: a stray space
    // would make a listing no item belongs to.
    values: {
      category: row.category.trim(),
      subcategory: row.subcategory.trim(),
      sellPrice: sellPrice!,
      buyPrice: buyPrice!,
    },
    errors,
  };
}

export default function ShopListingsPanel({ gameId }: { gameId: string }) {
  const [rows, setRows] = useState<RawRow[]>([]);
  const [loading, setLoading] = useState(true);
  const [loadError, setLoadError] = useState<string | null>(null);
  const [status, setStatus] = useState<string | null>(null);
  const [saving, setSaving] = useState(false);
  // The version of the list these rows started from, sent back on save.
  const [etag, setEtag] = useState<string | null>(null);
  const [conflict, setConflict] = useState(false);
  const [rowErrors, setRowErrors] = useState<Record<number, RowErrors>>({});

  useEffect(() => {
    getAdminShopListings(gameId)
      .then((loaded) => {
        setRows(loaded.rows.map(toRawRow));
        setEtag(loaded.etag);
      })
      .catch((err) => setLoadError(err instanceof Error ? err.message : "Failed to load shop listings"))
      .finally(() => setLoading(false));
  }, [gameId]);

  function updateRow(index: number, patch: Partial<RawRow>) {
    setRows((prev) => prev.map((row, i) => (i === index ? { ...row, ...patch } : row)));
  }

  // Removing a row here only edits local state -- putAdminShopListings (the
  // Save button) is a full-replace PUT with no per-item undo, so a misclick
  // here followed by an unrelated Save silently drops the listing
  // server-side with no way back. Confirm before it takes effect.
  function removeRow(index: number) {
    if (!window.confirm("Remove this shop listing? This won't take effect until you save.")) return;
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
      const loaded = await getAdminShopListings(gameId);
      setRows(loaded.rows.map(toRawRow));
      setEtag(loaded.etag);
      setRowErrors({});
      setConflict(false);
      setStatus("Loaded the latest shop listings.");
    } catch (err) {
      setStatus(err instanceof Error ? err.message : "Reload failed");
    } finally {
      setSaving(false);
    }
  }

  async function handleSave() {
    const nextRowErrors: Record<number, RowErrors> = {};
    const parsedRows: ShopListing[] = [];
    rows.forEach((row, i) => {
      const { values, errors } = validateRow(row);
      if (Object.keys(errors).length > 0) {
        nextRowErrors[i] = errors;
      } else if (values) {
        parsedRows.push(values);
      }
    });
    setRowErrors(nextRowErrors);
    if (Object.keys(nextRowErrors).length > 0) {
      setStatus("Fix the highlighted fields before saving.");
      return;
    }

    setSaving(true);
    setStatus(null);
    try {
      setEtag(await putAdminShopListings(gameId, parsedRows, etag));
      setConflict(false);
      setStatus("Shop listings saved.");
    } catch (err) {
      // The vault 400s with a plain-text message (e.g. "buyPrice must
      // exceed sellPrice for every listing") when any row fails
      // validation -- surfaced as-is, same pattern as the economy panel.
      if (err instanceof AdminEditConflictError) setConflict(true);
      setStatus(err instanceof Error ? err.message : "Save failed");
    } finally {
      setSaving(false);
    }
  }

  if (loading) return <p className="panel">Loading shop listings…</p>;
  if (loadError) return <p className="panel">{loadError}</p>;

  return (
    <section className="panel">
      <h3>Shop listings</h3>
      <div className="table-scroll">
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
                    onChange={(e) => updateRow(i, { sellPrice: e.target.value })}
                  />
                  {rowErrors[i]?.sellPrice && <div role="alert">{rowErrors[i]?.sellPrice}</div>}
                </td>
                <td>
                  <input
                    aria-label={`shop-buyPrice-${i}`}
                    type="number"
                    value={row.buyPrice}
                    onChange={(e) => updateRow(i, { buyPrice: e.target.value })}
                  />
                  {rowErrors[i]?.buyPrice && <div role="alert">{rowErrors[i]?.buyPrice}</div>}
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
      <button type="button" onClick={addRow}>
        Add row
      </button>
      <button type="button" className="primary" onClick={handleSave} disabled={saving}>
        Save shop listings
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
