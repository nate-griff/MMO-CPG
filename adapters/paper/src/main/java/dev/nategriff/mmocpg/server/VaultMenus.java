package dev.nategriff.mmocpg.server;

import com.google.gson.Gson;
import com.google.gson.JsonParseException;
import com.google.gson.reflect.TypeToken;
import dev.nategriff.mmocpg.ItemDisplay;
import dev.nategriff.mmocpg.VaultApiClient;
import dev.nategriff.mmocpg.net.Payloads;
import dev.nategriff.mmocpg.net.Protocol;
import dev.nategriff.mmocpg.net.Protocol.Op;
import dev.nategriff.mmocpg.net.Protocol.Result;
import net.kyori.adventure.text.Component;
import net.kyori.adventure.text.event.ClickEvent;
import net.kyori.adventure.text.format.NamedTextColor;
import net.kyori.adventure.text.format.TextDecoration;
import org.bukkit.Bukkit;
import org.bukkit.Material;
import org.bukkit.entity.Player;
import org.bukkit.event.EventHandler;
import org.bukkit.event.Listener;
import org.bukkit.event.inventory.ClickType;
import org.bukkit.event.inventory.InventoryClickEvent;
import org.bukkit.event.inventory.InventoryDragEvent;
import org.bukkit.inventory.Inventory;
import org.bukkit.inventory.InventoryHolder;
import org.bukkit.inventory.ItemStack;
import org.bukkit.inventory.meta.ItemMeta;

import java.lang.reflect.Type;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.function.Consumer;

/**
 * The vault as chest screens, for a player without the client mod. A screen holds
 * pictures of things, never the things themselves: every click in it is cancelled,
 * and an action names inventory slots or vault ids which the {@link VaultService}
 * checks again, as it does for the mod. Everything here runs on the server thread.
 */
final class VaultMenus implements Listener {
    private static final int SIZE = 54;
    /** The rows above the bar of buttons. */
    private static final int PAGE = 45;
    private static final int BACK = 45;
    private static final int PREVIOUS = 46;
    private static final int NEXT = 47;
    private static final int INFO = 49;
    private static final int ACTION = 51;
    private static final int OTHER_ACTION = 53;
    private static final int HOME_SHOP = 20;
    private static final int HOME_SEND = 22;
    private static final int HOME_VAULT = 24;
    private static final int HOME_CLAIM = 30;
    private static final int HOME_RETRY = 32;
    private static final int CLOSE = 49;
    private static final Gson GSON = new Gson();

    private enum Page { HOME, SHOP, SEND, VAULT, CLAIM }

    /** One player's screen. */
    private static final class Menu implements InventoryHolder {
        private final Player player;
        private final Inventory screen;
        private final Map<Integer, Consumer<ClickType>> buttons = new HashMap<>();
        private final Map<Integer, SlotPick> picks = new LinkedHashMap<>();
        private final Set<String> chosen = new LinkedHashSet<>();
        private Page page = Page.HOME;
        private int scroll;
        /** Counts page loads, so that an answer for a page since left is dropped. */
        private int load;

        private Menu(Player player) {
            this.player = player;
            this.screen = Bukkit.createInventory(this, SIZE, Component.text("Your vault"));
        }

        @Override
        public Inventory getInventory() {
            return screen;
        }
    }

    /**
     * A link a player asked for here. {@code before} is who they were linked as when
     * the code came, empty if nobody, and null until it comes.
     */
    private record Linking(String before) {}

    private final MmoCpgPlugin plugin;
    private final VaultService<Player> vault;
    private final Map<UUID, Payloads.Status> statuses = new HashMap<>();
    private final Map<UUID, Linking> linking = new HashMap<>();

    VaultMenus(MmoCpgPlugin plugin, VaultService<Player> vault) {
        this.plugin = plugin;
        this.vault = vault;
    }

    // ---- From the plugin ----

    void open(Player player) {
        greet(player);
        Menu menu = new Menu(player);
        show(menu, Page.HOME);
        player.openInventory(menu.screen);
    }

    void link(Player player) {
        if (!greet(player)) {
            tell(player, "Try again in a moment.");
            return;
        }
        linking.put(player.getUniqueId(), new Linking(null));
        tell(player, "Asking the vault for a link code...");
        vault.link(player);
    }

    void status(Player player, Payloads.Status status) {
        statuses.put(player.getUniqueId(), status);
        Linking asked = linking.get(player.getUniqueId());
        if (asked != null && !status.problem().isEmpty()) {
            linking.remove(player.getUniqueId());
            tell(player, status.problem());
        } else if (asked != null && asked.before() != null && status.linked()
                && !status.playerName().equals(asked.before())) {
            linking.remove(player.getUniqueId());
            tell(player, "Your vault is linked as " + status.playerName() + ".");
        }
        Menu menu = openMenu(player);
        if (menu == null) {
            return;
        }
        if (menu.page == Page.HOME) {
            show(menu, Page.HOME);
        } else if (menu.page == Page.SHOP || menu.page == Page.VAULT) {
            balance(menu, INFO);
        }
    }

    void linkCode(Player player, Payloads.LinkCode code) {
        // A player with the mod who pressed its button sees the code on its screen.
        if (!linking.containsKey(player.getUniqueId())) {
            return;
        }
        Payloads.Status status = statuses.get(player.getUniqueId());
        linking.put(player.getUniqueId(),
            new Linking(status != null && status.linked() ? status.playerName() : ""));
        player.sendMessage(Component.text("Your link code is ")
            .append(Component.text(code.code(), NamedTextColor.YELLOW)
                .clickEvent(ClickEvent.copyToClipboard(code.code())))
            .append(Component.text(". Enter it at ")
            .append(Component.text(code.dashboardUrl(), NamedTextColor.AQUA)
                .clickEvent(ClickEvent.openUrl(code.dashboardUrl()))))
            .append(Component.text(" while signed in.")));
    }

    void forget(Player player) {
        statuses.remove(player.getUniqueId());
        linking.remove(player.getUniqueId());
    }

    void closeAll() {
        for (Player player : Bukkit.getOnlinePlayers()) {
            if (openMenu(player) != null) {
                player.closeInventory();
            }
        }
    }

    // ---- Clicks ----

    @EventHandler
    public void clicked(InventoryClickEvent event) {
        if (!(event.getView().getTopInventory().getHolder() instanceof Menu menu)) {
            return;
        }
        // Every kind of click, in either half: nothing moves while the screen is open.
        event.setCancelled(true);
        ClickType click = event.getClick();
        if (click == ClickType.DOUBLE_CLICK) {
            return;
        }
        if (event.getClickedInventory() == menu.screen) {
            Consumer<ClickType> button = menu.buttons.get(event.getSlot());
            if (button != null) {
                // Changing the screen from inside its own click event is not safe.
                int load = menu.load;
                plugin.later(() -> {
                    if (menu.load == load && openMenu(menu.player) == menu) {
                        button.accept(click);
                    }
                });
            }
        } else if (event.getClickedInventory() == menu.player.getInventory() && menu.page == Page.SEND) {
            int slot = event.getSlot();
            plugin.later(() -> toggleStack(menu, slot));
        }
    }

    @EventHandler
    public void dragged(InventoryDragEvent event) {
        if (event.getView().getTopInventory().getHolder() instanceof Menu) {
            event.setCancelled(true);
        }
    }

    // ---- Pages ----

    private void show(Menu menu, Page page) {
        if (menu.page != page) {
            menu.scroll = 0;
            menu.chosen.clear();
            menu.picks.clear();
        }
        menu.page = page;
        menu.load++;
        switch (page) {
            case HOME -> home(menu);
            case SHOP -> read(menu, Op.SHOP_LIST, new TypeToken<List<VaultApiClient.ShopListing>>() {}.getType(),
                (List<VaultApiClient.ShopListing> listings) -> shop(menu, listings));
            case SEND -> send(menu);
            case VAULT -> myVault(menu);
            case CLAIM -> read(menu, Op.ACTIVE_SESSION, VaultApiClient.SessionResponse.class,
                (VaultApiClient.SessionResponse session) -> claim(menu, session));
        }
    }

    private void home(Menu menu) {
        clear(menu);
        Payloads.Status status = statuses.get(menu.player.getUniqueId());
        balance(menu, 4);
        if (status != null && status.linked()) {
            button(menu, HOME_SHOP, Material.EMERALD, "Shop", click -> show(menu, Page.SHOP),
                "Buy into your vault, or sell out of it");
            button(menu, HOME_SEND, Material.HOPPER, "Send items", click -> show(menu, Page.SEND),
                "Put items in your vault, or sell them");
            button(menu, HOME_VAULT, Material.ENDER_CHEST, "My vault", click -> show(menu, Page.VAULT),
                "Check items out to this world");
            button(menu, HOME_CLAIM, Material.CHEST, "Claim", click -> show(menu, Page.CLAIM),
                "Take what you checked out");
            button(menu, HOME_RETRY, Material.CLOCK, "Check again", click -> act(menu, Op.RETRY, Map.of()),
                "Ask about anything the vault has not answered");
        } else if (status != null) {
            button(menu, HOME_SEND, Material.NAME_TAG, "Link your vault", click -> {
                menu.player.closeInventory();
                link(menu.player);
            }, "Get a code to enter on the vault's site");
        }
        button(menu, CLOSE, Material.BARRIER, "Close", click -> menu.player.closeInventory());
    }

    private void shop(Menu menu, List<VaultApiClient.ShopListing> listings) {
        frame(menu, listings.size());
        for (int i = menu.scroll; i < listings.size() && i - menu.scroll < PAGE; i++) {
            VaultApiClient.ShopListing listing = listings.get(i);
            List<String> lore = new ArrayList<>();
            if (listing.buyPrice() > 0) {
                lore.add("Buy: " + listing.buyPrice() + " coins each");
                lore.add("Left click buys 1, with shift 64");
            }
            if (listing.sellPrice() > 0) {
                lore.add("Sell from your vault: " + listing.sellPrice() + " coins each");
                lore.add("Right click sells 1, with shift 64");
            }
            button(menu, i - menu.scroll, icon(listing.nativeItemId()), listing.subcategory(), click -> {
                Op op = click.isRightClick() ? Op.SELL : click.isLeftClick() ? Op.BUY : null;
                if (op != null) {
                    act(menu, op, Map.of("subcategory", listing.subcategory(),
                        "quantity", click.isShiftClick() ? 64 : 1));
                }
            }, lore.toArray(String[]::new));
        }
    }

    private void send(Menu menu) {
        clear(menu);
        // A slot that has changed since it was chosen is taken off the list.
        menu.picks.values().removeIf(pick -> {
            ItemStack now = menu.player.getInventory().getItem(pick.slot());
            return now == null || now.isEmpty() || now.getAmount() != pick.count()
                || !now.getType().getKey().toString().equals(pick.nativeItemId());
        });
        int at = 0;
        for (SlotPick pick : menu.picks.values()) {
            if (at == PAGE) {
                break;
            }
            ItemStack picture = menu.player.getInventory().getItem(pick.slot()).clone();
            menu.screen.setItem(at, picture);
            menu.buttons.put(at++, click -> toggleStack(menu, pick.slot()));
        }
        button(menu, BACK, Material.ARROW, "Back", click -> show(menu, Page.HOME));
        button(menu, PREVIOUS, Material.BUNDLE, "Choose all", click -> {
            for (int slot = 0; slot < PaperItems.STORAGE_SLOTS; slot++) {
                pick(menu, slot);
            }
            show(menu, Page.SEND);
        });
        button(menu, NEXT, Material.BUCKET, "Choose none", click -> {
            menu.picks.clear();
            show(menu, Page.SEND);
        });
        button(menu, INFO, Material.BOOK, "Click items in your inventory", click -> { },
            "They stay where they are until you send or sell them");
        if (!menu.picks.isEmpty()) {
            button(menu, ACTION, Material.CHEST, "Send to vault (" + menu.picks.size() + ")",
                click -> act(menu, Op.IMPORT, Map.of("stacks", List.copyOf(menu.picks.values()))));
            button(menu, OTHER_ACTION, Material.GOLD_INGOT, "Sell to shop (" + menu.picks.size() + ")",
                click -> act(menu, Op.SELL_DIRECT, Map.of("stacks", List.copyOf(menu.picks.values()))));
        }
    }

    private void toggleStack(Menu menu, int slot) {
        if (menu.page != Page.SEND || openMenu(menu.player) != menu) {
            return;
        }
        if (menu.picks.remove(slot) == null && !pick(menu, slot)) {
            ItemStack stack = menu.player.getInventory().getItem(slot);
            if (stack != null && !stack.isEmpty()) {
                tell(menu.player, "That carries data the vault cannot keep, so it stays with you.");
            }
        }
        show(menu, Page.SEND);
    }

    private boolean pick(Menu menu, int slot) {
        ItemStack stack = menu.player.getInventory().getItem(slot);
        if (stack == null || stack.isEmpty() || !PaperItems.dataKept(stack)) {
            return false;
        }
        menu.picks.put(slot, new SlotPick(slot, stack.getType().getKey().toString(), stack.getAmount()));
        return true;
    }

    private void myVault(Menu menu) {
        read(menu, Op.VAULT_ITEMS, new TypeToken<List<VaultApiClient.CanonicalItem>>() {}.getType(),
            (List<VaultApiClient.CanonicalItem> items) -> read(menu, Op.ELIGIBILITY,
                new TypeToken<List<VaultApiClient.EligibilityResult>>() {}.getType(),
                (List<VaultApiClient.EligibilityResult> verdicts) -> myVault(menu, items, verdicts)));
    }

    private void myVault(Menu menu, List<VaultApiClient.CanonicalItem> items,
            List<VaultApiClient.EligibilityResult> verdicts) {
        Map<String, VaultApiClient.EligibilityResult> byId = new HashMap<>();
        verdicts.forEach(verdict -> byId.put(verdict.itemId(), verdict));
        List<VaultApiClient.CanonicalItem> stored = items.stream()
            .filter(item -> item.id() != null && "Stored".equals(item.vaultState()))
            .toList();
        frame(menu, stored.size());
        for (int i = menu.scroll; i < stored.size() && i - menu.scroll < PAGE; i++) {
            VaultApiClient.CanonicalItem item = stored.get(i);
            VaultApiClient.EligibilityResult verdict = byId.get(item.id());
            boolean eligible = verdict != null && verdict.eligible();
            boolean ticked = menu.chosen.contains(item.id());
            String state = !eligible ? "Cannot come here: "
                    + (verdict == null || verdict.reason() == null ? "not eligible" : verdict.reason())
                : ticked ? "Chosen. Click to leave it" : "Click to choose it";
            button(menu, i - menu.scroll, icon(item.nativeItemId()), ItemDisplay.name(item), click -> {
                if (eligible) {
                    if (!menu.chosen.remove(item.id())) {
                        menu.chosen.add(item.id());
                    }
                    menu.load++;
                    myVault(menu, items, verdicts);
                }
            }, "Quantity: " + item.quantity(), state);
            if (ticked) {
                ItemStack shown = menu.screen.getItem(i - menu.scroll);
                ItemMeta meta = shown.getItemMeta();
                meta.setEnchantmentGlintOverride(true);
                shown.setItemMeta(meta);
                menu.screen.setItem(i - menu.scroll, shown);
            }
        }
        if (!menu.chosen.isEmpty()) {
            button(menu, ACTION, Material.LIME_DYE, "Check out (" + menu.chosen.size() + ")",
                click -> act(menu, Op.CHECKOUT_START, Map.of("itemIds", List.copyOf(menu.chosen))));
        }
    }

    private void claim(Menu menu, VaultApiClient.SessionResponse session) {
        clear(menu);
        button(menu, BACK, Material.ARROW, "Back", click -> show(menu, Page.HOME));
        if (session == null || session.items() == null) {
            button(menu, INFO, Material.BOOK, "Nothing is checked out", click -> { });
            return;
        }
        for (int i = 0; i < session.items().size() && i < PAGE; i++) {
            VaultApiClient.SessionItem item = session.items().get(i);
            button(menu, i, icon(item.nativeItemId()), ItemDisplay.name(item.item()), click -> { },
                "Quantity: " + item.item().quantity());
        }
        button(menu, ACTION, Material.LIME_DYE, "Claim",
            click -> act(menu, Op.CLAIM, Map.of("sessionId", session.id())),
            "What does not fit in your inventory stays in your vault");
    }

    // ---- Asking ----

    /** Loads something for the page being shown, and draws it if the player is still there. */
    private <T> void read(Menu menu, Op op, Type type, Consumer<T> draw) {
        clear(menu);
        button(menu, BACK, Material.ARROW, "Back", click -> show(menu, Page.HOME));
        button(menu, INFO, Material.CLOCK, "Asking the vault...", click -> { });
        int load = menu.load;
        vault.ask(menu.player, op, "{}", response -> plugin.later(() -> {
            if (menu.load != load || openMenu(menu.player) != menu) {
                return;
            }
            if (response.result() != Result.OK) {
                problem(menu, response.message());
                return;
            }
            try {
                T found = response.json().isEmpty() ? null : GSON.fromJson(response.json(), type);
                draw.accept(found);
            } catch (JsonParseException e) {
                problem(menu, "The vault's answer makes no sense.");
            }
        }));
    }

    private void act(Menu menu, Op op, Map<String, ?> args) {
        Player player = menu.player;
        vault.ask(player, op, GSON.toJson(args), response -> plugin.later(() -> {
            if (!player.isOnline()) {
                return;
            }
            response.message().lines().forEach(line -> tell(player, line));
            Menu open = openMenu(player);
            if (open != menu) {
                return;
            }
            menu.picks.clear();
            menu.chosen.clear();
            boolean checkedOut = op == Op.CHECKOUT_START && response.result() == Result.OK;
            show(menu, checkedOut ? Page.CLAIM : menu.page);
        }));
    }

    // ---- Drawing ----

    private static void clear(Menu menu) {
        menu.screen.clear();
        menu.buttons.clear();
    }

    private void problem(Menu menu, String message) {
        clear(menu);
        button(menu, BACK, Material.ARROW, "Back", click -> show(menu, Page.HOME));
        button(menu, INFO, Material.BARRIER, message, click -> { });
    }

    /** The bar under a list that may run to several pages. Turning a page asks the vault again. */
    private void frame(Menu menu, int entries) {
        clear(menu);
        menu.scroll = Math.max(0, Math.min(menu.scroll, (entries - 1) / PAGE * PAGE));
        button(menu, BACK, Material.ARROW, "Back", click -> show(menu, Page.HOME));
        if (menu.scroll > 0) {
            button(menu, PREVIOUS, Material.SPECTRAL_ARROW, "Previous page", click -> {
                menu.scroll -= PAGE;
                show(menu, menu.page);
            });
        }
        if (menu.scroll + PAGE < entries) {
            button(menu, NEXT, Material.SPECTRAL_ARROW, "Next page", click -> {
                menu.scroll += PAGE;
                show(menu, menu.page);
            });
        }
        balance(menu, INFO);
    }

    private void balance(Menu menu, int slot) {
        Payloads.Status status = statuses.get(menu.player.getUniqueId());
        if (status == null) {
            button(menu, slot, Material.CLOCK, "Asking the vault...", click -> { });
        } else if (!status.linked()) {
            button(menu, slot, Material.PAPER,
                status.problem().isEmpty() ? "No vault is linked yet" : status.problem(), click -> { });
        } else {
            button(menu, slot, Material.SUNFLOWER, "Balance: " + status.balance() + " coins", click -> { },
                status.problem().isEmpty() ? "Linked as " + status.playerName() : status.problem());
        }
    }

    private static void button(Menu menu, int slot, Material material, String name, Consumer<ClickType> press,
            String... lore) {
        ItemStack picture = ItemStack.of(material);
        ItemMeta meta = picture.getItemMeta();
        meta.displayName(plain(name, NamedTextColor.WHITE));
        List<Component> lines = new ArrayList<>();
        for (String line : lore) {
            lines.add(plain(line, NamedTextColor.GRAY));
        }
        meta.lore(lines);
        picture.setItemMeta(meta);
        menu.screen.setItem(slot, picture);
        menu.buttons.put(slot, press);
    }

    private static Component plain(String text, NamedTextColor color) {
        return Component.text(text == null ? "" : text, color).decoration(TextDecoration.ITALIC, false);
    }

    private static Material icon(String nativeItemId) {
        return PaperItems.material(nativeItemId).orElse(Material.PAPER);
    }

    private static Menu openMenu(Player player) {
        return player.getOpenInventory().getTopInventory().getHolder() instanceof Menu menu
            && menu.player == player ? menu : null;
    }

    /** Says hello for a player whose client does not, so that statuses reach this screen. */
    private boolean greet(Player player) {
        if (!vault.greeted(player)) {
            vault.hello(player, new Payloads.Hello(Protocol.VERSION));
        }
        return vault.greeted(player);
    }

    private static void tell(Player player, String line) {
        player.sendMessage(Component.text("[Vault] ", NamedTextColor.GOLD)
            .append(Component.text(line, NamedTextColor.WHITE)));
    }
}
