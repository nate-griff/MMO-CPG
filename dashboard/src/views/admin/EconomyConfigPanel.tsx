import { useState } from "react";
import { putEconomyConfig, type EconomyConfig } from "../../adminApi";

const FIELDS: { key: keyof EconomyConfig; label: string }[] = [
  { key: "startingSlots", label: "Starting slots" },
  { key: "slotsPerBand", label: "Slots per band" },
  { key: "bandBaseCost", label: "Band base cost" },
  { key: "bandGrowthPercent", label: "Band growth percent" },
  { key: "maxSlots", label: "Max slots" },
];

export default function EconomyConfigPanel({ initialConfig }: { initialConfig: EconomyConfig }) {
  const [values, setValues] = useState<EconomyConfig>(initialConfig);
  const [status, setStatus] = useState<string | null>(null);
  const [saving, setSaving] = useState(false);

  function handleChange(key: keyof EconomyConfig, raw: string) {
    const n = Number(raw);
    setValues((prev) => ({ ...prev, [key]: Number.isNaN(n) ? prev[key] : n }));
  }

  async function handleSubmit(e: React.FormEvent) {
    e.preventDefault();
    setSaving(true);
    setStatus(null);
    try {
      const saved = await putEconomyConfig(values);
      setValues(saved);
      setStatus("Economy config saved.");
    } catch (err) {
      // The vault 400s with a plain-text validation message (e.g.
      // "invalid economy config values") -- errorMessage() in adminApi.ts
      // already surfaces that text as err.message, so it just needs to be
      // shown as-is.
      setStatus(err instanceof Error ? err.message : "Save failed");
    } finally {
      setSaving(false);
    }
  }

  return (
    <section>
      <h3>Economy config</h3>
      <form onSubmit={handleSubmit}>
        {FIELDS.map(({ key, label }) => (
          <div key={key}>
            <label htmlFor={`economy-${key}`}>{label}</label>
            <input
              id={`economy-${key}`}
              type="number"
              value={values[key]}
              onChange={(e) => handleChange(key, e.target.value)}
            />
          </div>
        ))}
        <button type="submit" disabled={saving}>
          Save economy config
        </button>
      </form>
      {status && <p>{status}</p>}
    </section>
  );
}
