package dev.nategriff.mmocpg.gui;

import dev.nategriff.mmocpg.InventoryScanner.ScannedStack;
import dev.nategriff.mmocpg.ServerGateway;
import dev.nategriff.mmocpg.ServerMode;
import dev.nategriff.mmocpg.VaultApiClient;
import dev.nategriff.mmocpg.VaultApiClient.EnchantmentReport;
import dev.nategriff.mmocpg.VaultApiClient.ImportItem;
import dev.nategriff.mmocpg.VaultApiClient.ShopListing;
import dev.nategriff.mmocpg.net.Payloads;
import dev.nategriff.mmocpg.net.Protocol;
import dev.nategriff.mmocpg.net.Protocol.Op;
import dev.nategriff.mmocpg.net.Protocol.Result;
import net.minecraft.SharedConstants;
import net.minecraft.server.Bootstrap;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.util.List;
import java.util.Map;
import java.util.Set;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

class ServerTabsTest {
    private static final int BOOTS = 36;

    private ServerMode mode;

    @BeforeAll
    static void bootstrapGameRegistries() {
        SharedConstants.tryDetectVersion();
        Bootstrap.bootStrap();
    }

    @BeforeEach
    void setUp() {
        mode = ServerMode.enter();
    }

    @AfterEach
    void tearDown() {
        mode.close();
    }

    private static ScannedStack stack(int slot, String id, long count, String dataNotKept, EnchantmentReport... enchantments) {
        return new ScannedStack(slot, new ImportItem(id, count, null, null, List.of(enchantments)), dataNotKept);
    }

    @Test
    void wornGearAndWhatTheVaultCannotKeepAreNotPreselected() {
        assertEquals(Set.of(0), ServerImportTab.preselected(List.of(
            stack(0, "minecraft:coal", 7, null),
            stack(1, "minecraft:coal", 7, "custom name"),
            stack(BOOTS, "minecraft:iron_boots", 1, null))));
    }

    @Test
    void whatThePlayerTickedOrUntickedSurvivesANewScan() {
        List<ScannedStack> scanned = List.of(
            stack(0, "minecraft:coal", 7, null),
            stack(1, "minecraft:dirt", 1, null),
            stack(2, "minecraft:stick", 1, "custom name"),
            stack(BOOTS, "minecraft:iron_boots", 1, null));
        assertEquals(Set.of(1, BOOTS), ServerImportTab.ticked(scanned, Map.of(
            0, new ServerImportTab.Choice("minecraft:coal", false),
            2, new ServerImportTab.Choice("minecraft:stick", true),
            BOOTS, new ServerImportTab.Choice("minecraft:iron_boots", true))));
        // Another item in the slot gets the default tick.
        assertEquals(Set.of(0, 1),
            ServerImportTab.ticked(scanned, Map.of(0, new ServerImportTab.Choice("minecraft:gravel", false))));
    }

    @Test
    void aStackIsNamedByItsSlotAndWhatWasSeenThere() {
        List<ScannedStack> scanned = List.of(stack(3, "minecraft:coal", 7, null), stack(4, "minecraft:dirt", 1, null));
        mode.gateway.act(Op.IMPORT, ServerImportTab.picks(scanned, Set.of(3)));
        assertEquals("{\"stacks\":[{\"slot\":3,\"nativeItemId\":\"minecraft:coal\",\"count\":7}]}", mode.last().argsJson());
    }

    @Test
    void onlyPlainStacksTheShopBuysAreSold() {
        List<ShopListing> listings = List.of(
            new ShopListing("Fuel", "Coal", 1, 2, "minecraft:coal"),
            new ShopListing("Tool", "Sword", 5, 9, "minecraft:iron_sword"),
            new ShopListing("Fuel", "Rocket", 0, 9, "minecraft:firework_rocket"),
            new ShopListing("Other", "Unknown", 5, 9, null));
        ScannedStack coal = stack(0, "minecraft:coal", 7, null);
        assertEquals(List.of(coal), ServerShopTab.sellable(List.of(
            coal,
            stack(1, "minecraft:coal", 7, "custom name"),
            stack(2, "minecraft:iron_sword", 1, null, new EnchantmentReport("sharpness", 3)),
            stack(3, "minecraft:firework_rocket", 7, null),
            stack(4, "minecraft:dirt", 7, null),
            stack(BOOTS, "minecraft:coal", 1, null)), listings));
    }

    @Test
    void anOutcomeIsOnlyBriefIfItIsOneShortLineAndFinal() {
        mode.gateway.act(Op.BUY, new ServerGateway.Trade("Coal", 1));
        mode.answerLast(Op.BUY, Result.OK, "{\"lines\":[\"Bought Coal x1.\"]}", "");
        assertTrue(ServerTab.isBrief(mode.gateway));
        mode.gateway.act(Op.BUY, new ServerGateway.Trade("Coal", 1));
        mode.answerLast(Op.BUY, Result.UNRESOLVED, "{\"lines\":[\"No answer.\"]}", "");
        assertFalse(ServerTab.isBrief(mode.gateway));
    }

    @Test
    void myVaultListsWhatTheServerSends() {
        MyVaultTab tab = new MyVaultTab();
        tab.fetchItems(mode.gateway);
        assertTrue(tab.loading());
        mode.answerLast(Op.VAULT_ITEMS, Result.OK, "[{\"id\":\"i1\",\"quantity\":7}]", "");
        assertEquals(List.of("i1"), tab.items().stream().map(VaultApiClient.CanonicalItem::id).toList());

        tab.fetchItems(mode.gateway);
        mode.answerLast(Op.VAULT_ITEMS, Result.REFUSED, "", "Link first.");
        assertEquals("Link first.", tab.errorMessage());

        tab.fetchItems(mode.gateway);
        mode.answerLast(Op.VAULT_ITEMS, Result.OK, "{", "");
        assertTrue(tab.errorMessage().contains("cannot read"));
    }

    @Test
    void theLinkTabSaysWhereTheLinkStands() {
        assertEquals("Asking the server about your vault...", ServerLinkTab.message(mode.gateway));
        mode.status(Protocol.VERSION, false, 0, "");
        mode.gateway.requestLink();
        assertEquals("Asking the server for a code...", ServerLinkTab.message(mode.gateway));
        mode.status(Protocol.VERSION, false, 0, "Too many link codes.");
        assertEquals("Too many link codes.", ServerLinkTab.message(mode.gateway));
        mode.linked(5);
        assertTrue(ServerLinkTab.message(mode.gateway).startsWith("Linked to the vault of alex."));
        mode.status(Protocol.VERSION + 1, false, 0, "");
        assertEquals(ServerGateway.UPDATE_THE_MOD, ServerLinkTab.message(mode.gateway));
    }

    @Test
    void aReadWithoutAnAnswerDoesNotSoundLikeAnAction() {
        assertEquals("The server has not answered. Open this tab again to retry.",
            ServerTab.refusal(new Payloads.Response(0, Result.UNRESOLVED, "", "x")));
        assertEquals("x", ServerTab.refusal(new Payloads.Response(3, Result.REFUSED, "", "x")));
    }
}
