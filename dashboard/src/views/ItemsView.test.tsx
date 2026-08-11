import { render, screen } from "@testing-library/react";
import { describe, it, expect } from "vitest";
import ItemsView from "./ItemsView";
import type { CanonicalItem } from "../api";

function makeItem(overrides: Partial<CanonicalItem> = {}): CanonicalItem {
  return {
    id: "item-1",
    ownerId: "p1",
    category: "Weapon",
    subcategory: "Sword",
    tier: 10,
    material: "Diamond",
    stats: {},
    quantity: 1,
    originGame: "minecraft",
    originItemId: "minecraft:diamond_sword",
    tags: ["enchant:sharpness:5"],
    vaultState: "Stored",
    ...overrides,
  };
}

describe("ItemsView", () => {
  it("shows an empty state with no items", () => {
    render(<ItemsView items={[]} />);
    expect(screen.getByText("No items yet.")).toBeInTheDocument();
  });

  it("names an item in full, enchantments included", () => {
    render(<ItemsView items={[makeItem()]} />);

    expect(screen.getByText("Enchanted Diamond Sword (Sharpness V)")).toBeInTheDocument();
  });

  it("keeps the tier, category and vault state visible alongside the name", () => {
    render(<ItemsView items={[makeItem()]} />);

    // Tier survives crossing games, so it stays on the card even though the
    // name already says exactly what the item is.
    expect(screen.getByText("T10")).toBeInTheDocument();
    expect(screen.getByText("Weapon")).toBeInTheDocument();
    expect(screen.getByText("Stored")).toBeInTheDocument();
  });

  it("shows a stack count only when more than one is held", () => {
    const { unmount } = render(<ItemsView items={[makeItem({ quantity: 1 })]} />);
    expect(screen.queryByText(/^x\d+$/)).not.toBeInTheDocument();
    unmount();

    render(
      <ItemsView
        items={[
          makeItem({
            category: "Resource",
            subcategory: "Coal",
            material: undefined,
            tags: [],
            quantity: 64,
          }),
        ]}
      />,
    );
    expect(screen.getByText("Coal")).toBeInTheDocument();
    expect(screen.getByText("x64")).toBeInTheDocument();
  });

  it("renders one card per item", () => {
    render(
      <ItemsView
        items={[makeItem(), makeItem({ id: "item-2", subcategory: "Pickaxe", tags: [] })]}
      />,
    );

    expect(screen.getAllByRole("listitem")).toHaveLength(2);
    expect(screen.getByText("Diamond Pickaxe")).toBeInTheDocument();
  });
});
