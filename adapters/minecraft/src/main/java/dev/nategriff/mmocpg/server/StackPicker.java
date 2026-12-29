package dev.nategriff.mmocpg.server;

import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Optional;
import java.util.Set;

/** Checks the slots a client named against what the server sees there. */
final class StackPicker {
    /** More than a player has slots, and within what one import preview takes. */
    static final int MAX_PICKS = 64;

    /**
     * @param problem why the request as a whole is refused, or null
     * @param stacks  the stacks that match
     * @param lines   one line for each that does not
     */
    record Picked(String problem, List<StackView> stacks, List<String> lines) {}

    private StackPicker() {}

    static Picked look(InventoryPort port, List<SlotPick> picks) {
        if (picks == null || picks.isEmpty() || picks.size() > MAX_PICKS) {
            return refused("Nothing was chosen.");
        }
        Set<Integer> slots = new HashSet<>();
        for (SlotPick pick : picks) {
            if (pick == null || !slots.add(pick.slot())) {
                return refused("That request makes no sense to this server.");
            }
        }
        return port.inTick(() -> {
            if (!port.canAct()) {
                return refused("You must be alive and in survival or adventure mode.");
            }
            List<StackView> stacks = new ArrayList<>();
            List<String> lines = new ArrayList<>();
            for (SlotPick pick : picks) {
                Optional<StackView> found = port.stackAt(pick.slot())
                    .filter(stack -> stack.nativeItemId().equals(pick.nativeItemId()) && stack.count() == pick.count());
                if (found.isEmpty()) {
                    lines.add("Slot " + pick.slot() + " no longer holds what you chose, so it was left alone.");
                } else if (!found.get().dataKept()) {
                    lines.add(PendingSender.name(found.get().nativeItemId(), found.get().count())
                        + " carries data the vault cannot keep, so it was left alone.");
                } else {
                    stacks.add(found.get());
                }
            }
            return new Picked(null, stacks, lines);
        });
    }

    private static Picked refused(String problem) {
        return new Picked(problem, List.of(), List.of());
    }
}
