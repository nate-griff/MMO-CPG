# Web design language

How the web dashboard (player and admin pages in `dashboard/`) looks, and how to
keep new pages looking like the rest. The styles themselves are in
[`dashboard/src/index.css`](../dashboard/src/index.css).

**In-game screens are out of scope.** The Minecraft and Stardew Valley vault
screens follow their own game's look, so they read as part of that game.

## The idea

The vault is a strongroom between games. The pages around it stay quiet, flat and
easy to scan, so that what a player came to see (items, coins, what is out and
what is stored) stands out. The colours start from the project's own mark, a gold
exchange arrow on navy.

1. **Quiet chrome.** Surfaces are neutral navy greys. Colour means something.
2. **One accent.** Gold marks the main action, the current tab and item tiers.
3. **Status colours are only for status.** They are never decoration.
4. **Machine facts in mono.** Coins, prices, counts, tiers, IDs and dates.
5. **Flat, with hairlines.** Borders separate things. No heavy shadows.
6. **Words carry the meaning.** Colour backs up a label and never replaces it.

## Colour

Both themes follow the system setting. Use the CSS variables, never a raw value.

| Variable | Dark | Light | Use |
| --- | --- | --- | --- |
| `--canvas` | `#0e1118` | `#f6f5f1` | Page background |
| `--surface` | `#161b26` | `#ffffff` | Cards, panels, tables |
| `--surface-2` | `#1f2636` | `#efede6` | Secondary buttons, hover, table heads |
| `--line` | `#2b3447` | `#dcd9ce` | Borders |
| `--line-strong` | `#66748f` | `#8b8776` | Borders of fields and buttons |
| `--ink` | `#eef1f7` | `#161c2c` | Headings and values |
| `--ink-2` | `#a7b0c2` | `#545c72` | Body and labels |
| `--accent` | `#f2c14e` | `#f2c14e` | Main button fill, meter |
| `--on-accent` | `#1f2a44` | `#1f2a44` | Text on `--accent` |
| `--accent-text` | `#f2c14e` | `#755300` | Links, tiers, current tab |
| `--ok` | `#52cf8e` | `#17703f` | Item stored in the vault |
| `--out` | `#7db0ff` | `#2453bd` | Item out in a game |
| `--warn` | `#f2a552` | `#8f5200` | Item locked, needs a look |
| `--danger` | `#ff8078` | `#b02a22` | Removes or revokes; errors |

## Type

System fonts only, so the pages load nothing from another site.

- UI: `system-ui`. Body 15px, tables and controls 14px.
- Mono: `ui-monospace`.
- Headings: page 22px, section 18px, panel 15px; weight 600, slightly tight.
- Small labels: 11px mono, uppercase, spaced out (table heads, item category).

## Shape and space

- Spacing on a 4px grid.
- Corners: 6px for controls, 10px for cards and panels, pill for tabs and chips.
- Page width 960px for players and 1200px for admins. Wide tables scroll inside
  their own box, not the whole page.

## Parts

| Part | How to use it |
| --- | --- |
| Button | Plain `<button>` is secondary. `className="primary"` for the one main action of a form or panel. `className="danger"` for anything that removes, revokes or discards. |
| Tabs | `<nav className="tabs">`. The current one has `aria-current="page"` or `aria-pressed="true"`. |
| Panel | `<section className="panel">` around one job, with its heading first. |
| Table | Wrap in `<div className="table-scroll">`. |
| Message | `<p className="notice">` for the result of an action. `role="alert"` for a field error. |
| Badge | `.badge`, plus `.badge-tier` for tiers. |
| Item card | `.item-card` with `data-state` set to the vault state, which colours its dot. |

## What this borrows

Written after reading public design notes for Krea (keep the chrome neutral),
Firebase (dense data with typed chips), CircleCI (status colours that only mean
status, mono for machine facts) and Modal (flat dark surfaces, one signal
colour). No logo, name, typeface or identity of theirs is used.
