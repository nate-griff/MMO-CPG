import { useState } from "react";
import {
  AdminEditConflictError,
  getEconomyConfig,
  putEconomyConfig,
  type EconomyConfig,
} from "../../adminApi";

const FIELDS: { key: keyof EconomyConfig; label: string }[] = [
  { key: "startingSlots", label: "Starting slots" },
  { key: "slotsPerBand", label: "Slots per band" },
  { key: "bandBaseCost", label: "Band base cost" },
  { key: "bandGrowthPercent", label: "Band growth percent" },
  { key: "maxSlots", label: "Max slots" },
  { key: "sellItemsPerMinute", label: "Items a player can sell a minute" },
  { key: "sellItemsPerHour", label: "Items a player can sell an hour" },
  { key: "sellCoinsPerHour", label: "Coins a player can earn selling an hour" },
];

type RawValues = Record<keyof EconomyConfig, string>;
type FieldErrors = Partial<Record<keyof EconomyConfig, string>>;

function toRawValues(config: EconomyConfig): RawValues {
  return {
    startingSlots: String(config.startingSlots),
    slotsPerBand: String(config.slotsPerBand),
    bandBaseCost: String(config.bandBaseCost),
    bandGrowthPercent: String(config.bandGrowthPercent),
    maxSlots: String(config.maxSlots),
    sellItemsPerMinute: String(config.sellItemsPerMinute),
    sellItemsPerHour: String(config.sellItemsPerHour),
    sellCoinsPerHour: String(config.sellCoinsPerHour),
  };
}

// validateEconomyConfig mirrors the checks in vault-worker/src/routes/admin.ts
// (StartingSlots/SlotsPerBand/BandBaseCost >= 1, BandGrowthPercent >= 0,
// MaxSlots >= StartingSlots, and the selling limits) client-side, so a bad value gets a clear inline
// error before a PUT is even sent rather than only after a round trip.
//
// It also closes issue #113's EconomyConfigPanel gap: `Number("")` coerces to
// `0` in JavaScript, so the previous version of this component (which parsed
// every keystroke immediately via `Number(raw)`) silently turned a cleared
// field into a submitted `0` instead of surfacing an error. Tracking each
// field's raw text in state (see the component below) and only parsing it
// here, at validate/submit time, lets an empty field be told apart from an
// intentionally-typed `0` and rejected as "required" instead.
function validateEconomyConfig(raw: RawValues): { values: EconomyConfig; errors: FieldErrors } | { values: null; errors: FieldErrors } {
  const errors: FieldErrors = {};
  const parsed = {} as EconomyConfig;

  for (const { key, label } of FIELDS) {
    const text = raw[key].trim();
    if (text === "") {
      errors[key] = `${label} is required.`;
      continue;
    }
    const n = Number(text);
    if (!Number.isFinite(n)) {
      errors[key] = `${label} must be a number.`;
      continue;
    }
    parsed[key] = n;
  }
  if (Object.keys(errors).length > 0) return { values: null, errors };

  if (parsed.startingSlots < 1) errors.startingSlots = "Starting slots must be at least 1.";
  if (parsed.slotsPerBand < 1) errors.slotsPerBand = "Slots per band must be at least 1.";
  if (parsed.bandBaseCost < 1) errors.bandBaseCost = "Band base cost must be at least 1.";
  if (parsed.bandGrowthPercent < 0) errors.bandGrowthPercent = "Band growth percent cannot be negative.";
  if (parsed.maxSlots < parsed.startingSlots) errors.maxSlots = "Max slots must be at least starting slots.";
  if (parsed.sellItemsPerMinute < 1) errors.sellItemsPerMinute = "Items a minute must be at least 1.";
  if (parsed.sellItemsPerHour < parsed.sellItemsPerMinute) errors.sellItemsPerHour = "Items an hour must be at least items a minute.";
  // The vault also refuses a coin limit below the highest price the shop pays.
  if (parsed.sellCoinsPerHour < 1) errors.sellCoinsPerHour = "Coins an hour must be at least 1.";
  if (Object.keys(errors).length > 0) return { values: null, errors };

  return { values: parsed, errors: {} };
}

export default function EconomyConfigPanel({
  initialConfig,
  initialEtag,
}: {
  initialConfig: EconomyConfig;
  initialEtag: string | null;
}) {
  const [raw, setRaw] = useState<RawValues>(() => toRawValues(initialConfig));
  const [errors, setErrors] = useState<FieldErrors>({});
  const [status, setStatus] = useState<string | null>(null);
  const [saving, setSaving] = useState(false);
  // The version of the config these fields started from, sent back on save.
  const [etag, setEtag] = useState(initialEtag);
  const [conflict, setConflict] = useState(false);

  function handleChange(key: keyof EconomyConfig, text: string) {
    setRaw((prev) => ({ ...prev, [key]: text }));
  }

  // Only offered after a conflict. It replaces the admin's unsaved edits, so it
  // never runs on its own: they stay on screen until the admin chooses this.
  async function handleReload() {
    setSaving(true);
    try {
      const loaded = await getEconomyConfig();
      setRaw(toRawValues(loaded.config));
      setEtag(loaded.etag);
      setErrors({});
      setConflict(false);
      setStatus("Loaded the latest economy config.");
    } catch (err) {
      setStatus(err instanceof Error ? err.message : "Reload failed");
    } finally {
      setSaving(false);
    }
  }

  async function handleSubmit(e: React.FormEvent) {
    e.preventDefault();
    const { values, errors: validationErrors } = validateEconomyConfig(raw);
    setErrors(validationErrors);
    if (!values) return;

    setSaving(true);
    setStatus(null);
    try {
      const saved = await putEconomyConfig(values, etag);
      setRaw(toRawValues(saved.config));
      setEtag(saved.etag);
      setConflict(false);
      setStatus("Economy config saved.");
    } catch (err) {
      // The vault 400s with a plain-text validation message (e.g.
      // "invalid economy config values") -- errorMessage() in adminApi.ts
      // already surfaces that text as err.message, so it just needs to be
      // shown as-is.
      if (err instanceof AdminEditConflictError) setConflict(true);
      setStatus(err instanceof Error ? err.message : "Save failed");
    } finally {
      setSaving(false);
    }
  }

  return (
    <section className="panel">
      <h3>Economy config</h3>
      <form onSubmit={handleSubmit}>
        <div className="fields">
          {FIELDS.map(({ key, label }) => (
            <div key={key}>
              <label htmlFor={`economy-${key}`}>{label}</label>
              <input
                id={`economy-${key}`}
                type="number"
                value={raw[key]}
                onChange={(e) => handleChange(key, e.target.value)}
              />
              {errors[key] && <p role="alert">{errors[key]}</p>}
            </div>
          ))}
        </div>
        <button type="submit" className="primary" disabled={saving}>
          Save economy config
        </button>
      </form>
      {status && <p className="notice">{status}</p>}
      {conflict && (
        <button type="button" className="danger" onClick={handleReload} disabled={saving}>
          Discard my changes and reload
        </button>
      )}
    </section>
  );
}
