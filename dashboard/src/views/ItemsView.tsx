import type { CanonicalItem } from "../api";

export default function ItemsView({ items }: { items: CanonicalItem[] }) {
  if (items.length === 0) {
    return <p>No items yet.</p>;
  }
  return (
    <ul>
      {items.map((item) => (
        <li key={item.id}>
          {item.category} — {item.subcategory}
          {item.material ? ` (${item.material})` : ""} — T{item.tier} — x{item.quantity} —{" "}
          {item.vaultState}
        </li>
      ))}
    </ul>
  );
}
