import type { CanonicalItem } from "../api";
import { formatItemName } from "../itemDisplay";

/**
 * The vault as a grid of inventory slots. Each card carries the item's own
 * identity (its readable name, enchantments included) plus the two facts that
 * only mean something outside the game it came from: its tier, and whether the
 * vault is currently holding it.
 */
export default function ItemsView({ items }: { items: CanonicalItem[] }) {
  if (items.length === 0) {
    return <p>No items yet.</p>;
  }
  return (
    <ul className="item-grid">
      {items.map((item) => (
        <li key={item.id} className="item-card" data-state={item.vaultState}>
          <div className="item-head">
            {/* Category, not material — the material is already part of the name. */}
            <span className="item-category">{item.category}</span>
            <span className="badge badge-tier">T{item.tier}</span>
          </div>
          <p className="item-name">{formatItemName(item)}</p>
          <div className="item-foot">
            <span className="item-state">{item.vaultState}</span>
            {/* Single items show no count, the way an inventory slot doesn't. */}
            {item.quantity > 1 && <span className="item-qty">x{item.quantity}</span>}
          </div>
        </li>
      ))}
    </ul>
  );
}
