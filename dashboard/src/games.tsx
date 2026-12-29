import { useState } from "react";

/** The games the vault trades with. */
export const GAMES = [
  { id: "minecraft", name: "Minecraft" },
  { id: "stardew", name: "Stardew Valley" },
] as const;

export type GameId = (typeof GAMES)[number]["id"];

const STORAGE_KEY = "mmo-cpg:game";

function storedGame(): GameId {
  try {
    const stored = localStorage.getItem(STORAGE_KEY);
    const known = GAMES.find((game) => game.id === stored);
    if (known) return known.id;
  } catch {
    // localStorage unavailable (e.g. private browsing) — fall back to default.
  }
  return "minecraft";
}

/** A game's display name, or its id when this dashboard does not know it. */
export function gameName(id: string): string {
  return GAMES.find((game) => game.id === id)?.name ?? id;
}

/** The chosen game, remembered from one view to the next. */
export function useGame(): [GameId, (id: GameId) => void] {
  const [gameId, setGameId] = useState<GameId>(storedGame);
  function choose(id: GameId) {
    setGameId(id);
    try {
      localStorage.setItem(STORAGE_KEY, id);
    } catch {
      // Not remembered; the choice still holds for this view.
    }
  }
  return [gameId, choose];
}

export function GamePicker({
  value,
  onChange,
  disabled,
}: {
  value: GameId;
  onChange: (id: GameId) => void;
  disabled?: boolean;
}) {
  return (
    <p className="row">
      <label htmlFor="game">Game</label>{" "}
      <select
        id="game"
        value={value}
        disabled={disabled}
        onChange={(e) => onChange(e.target.value as GameId)}
      >
        {GAMES.map((game) => (
          <option key={game.id} value={game.id}>
            {game.name}
          </option>
        ))}
      </select>
    </p>
  );
}
