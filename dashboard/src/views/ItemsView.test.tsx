import { render, screen } from "@testing-library/react";
import { describe, it, expect } from "vitest";
import ItemsView from "./ItemsView";
import type { CanonicalItem } from "../api";

describe("ItemsView", () => {
  it("shows an empty state with no items", () => {
    render(<ItemsView items={[]} />);
    expect(screen.getByText("No items yet.")).toBeInTheDocument();
  });

  it("shows category, tier, material, and quantity for each item", () => {
    const items: CanonicalItem[] = [
      {
        id: "item-1", ownerId: "p1", category: "Weapon", subcategory: "Sword",
        tier: 10, material: "Diamond", stats: {}, quantity: 1,
        originGame: "minecraft", originItemId: "minecraft:diamond_sword",
        tags: ["enchant:sharpness:5"], vaultState: "Stored",
      },
    ];
    render(<ItemsView items={items} />);
    expect(screen.getByText(/Sword/)).toBeInTheDocument();
    expect(screen.getByText(/Diamond/)).toBeInTheDocument();
    expect(screen.getByText(/T10/)).toBeInTheDocument();
    expect(screen.getByText(/Stored/)).toBeInTheDocument();
  });
});
