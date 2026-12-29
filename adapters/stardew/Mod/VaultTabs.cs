using System.Runtime.CompilerServices;
using Microsoft.Xna.Framework;
using Microsoft.Xna.Framework.Graphics;
using MmoCpg.Stardew.Core;
using StardewModdingAPI;
using StardewModdingAPI.Events;
using StardewValley;
using StardewValley.Menus;

namespace MmoCpg.Stardew;

/// <summary>
/// Puts the mod's tab in the game menu, just before Options, and opens it on the
/// menu key.
///
/// The page goes at the end of the menu's pages and its tab is drawn by the mod,
/// so the game's own tab numbers stay as they were: whatever opens the menu at
/// Options, this mod or another, still gets Options.
/// </summary>
internal sealed class VaultTabs
{
    private const int TabWidth = 64;

    /// <summary>What was added to one game menu.</summary>
    private sealed class Added
    {
        /// <summary>The Options tab that was moved, and where to, to tell when the menu has laid its tabs out again.</summary>
        public ClickableComponent? Moved;
        public int MovedTo;
        public Rectangle Bounds;
        public VaultPage Page = null!;
    }

    private readonly IModHelper helper;
    private readonly StardewAdapter adapter;
    private readonly SmapiGame game;
    private readonly Action<Func<CancellationToken, Task>> run;
    private readonly ModConfig config;
    private readonly ConditionalWeakTable<GameMenu, Added> menus = new();
    private Item? icon;

    public VaultTabs(IModHelper helper, StardewAdapter adapter, SmapiGame game, Action<Func<CancellationToken, Task>> run, ModConfig config)
    {
        this.helper = helper;
        this.adapter = adapter;
        this.game = game;
        this.run = run;
        this.config = config;
        helper.Events.Input.ButtonPressed += this.OnButtonPressed;
        helper.Events.Display.RenderedActiveMenu += this.OnRendered;
        helper.Events.GameLoop.UpdateTicked += this.OnTicked;
    }

    /// <summary>The mod's part of an open game menu, added if it is not there yet. Null if the menu has no Options tab.</summary>
    private Added? Attach(GameMenu menu)
    {
        var options = menu.tabs.FirstOrDefault(t => t.name == "options");
        if (options is null)
        {
            return null;
        }
        if (!this.menus.TryGetValue(menu, out var added))
        {
            added = new Added
            {
                Page = new VaultPage(
                    menu.xPositionOnScreen, menu.yPositionOnScreen, menu.width, menu.height,
                    this.adapter, this.game, this.run, this.config.MenuKey.ToString()),
            };
            this.menus.Add(menu, added);
        }
        if (added.Moved != options || added.MovedTo != options.bounds.X)
        {
            added.Bounds = new Rectangle(options.bounds.X, options.bounds.Y, TabWidth, options.bounds.Height);
            // Options and the tabs after it make room.
            foreach (var tab in menu.tabs.Where(t => t.bounds.X >= added.Bounds.X))
            {
                tab.bounds.X += TabWidth;
            }
            added.Moved = options;
            added.MovedTo = options.bounds.X;
        }
        // The map tab gives the menu another size; the page keeps the ordinary one.
        if (menu.currentTab != GameMenu.mapTab)
        {
            added.Page.xPositionOnScreen = menu.xPositionOnScreen;
            added.Page.yPositionOnScreen = menu.yPositionOnScreen;
        }
        if (!menu.pages.Contains(added.Page))
        {
            menu.pages.Add(added.Page);
        }
        return added;
    }

    private void Show(GameMenu menu, Added added)
    {
        var target = menu.pages.IndexOf(added.Page);
        // Ask before leaving a page, as the game's own tabs do. Crafting says no while a crafted item is on the
        // pointer: the menu only tidies up the page it closes on, so switching then would lose the item.
        if (menu.currentTab != target && menu.currentTab < menu.pages.Count
            && (GameMenu.forcePreventClose || !menu.pages[menu.currentTab].readyToClose()))
        {
            return;
        }
        // Leaving the map takes the game's own tab change, which gives the menu its size back.
        if (menu.currentTab == GameMenu.mapTab)
        {
            menu.changeTab(0, playSound: false);
        }
        menu.currentTab = target;
        added.Page.Refresh();
        Game1.playSound("smallSelect");
    }

    /// <summary>A link code that arrives with the menu closed opens the mod's page, which shows it with its copy button.</summary>
    private void OnTicked(object? sender, UpdateTickedEventArgs e)
    {
        if (this.game.LinkCode is not null && Context.IsPlayerFree)
        {
            this.Open();
        }
        // If a resized window made the menu build its pages again while the mod's was up, put it back before the next draw.
        if (Game1.activeClickableMenu is GameMenu menu && this.menus.TryGetValue(menu, out var added)
            && menu.currentTab >= menu.pages.Count && !menu.pages.Contains(added.Page))
        {
            menu.pages.Add(added.Page);
            menu.currentTab = menu.pages.Count - 1;
        }
    }

    private void Open()
    {
        if (Context.IsPlayerFree)
        {
            Game1.activeClickableMenu = new GameMenu(playOpeningSound: false);
        }
        if (Game1.activeClickableMenu is GameMenu menu && menu.GetChildMenu() is null && this.Attach(menu) is { } added)
        {
            this.Show(menu, added);
        }
    }

    private void OnButtonPressed(object? sender, ButtonPressedEventArgs e)
    {
        if (!Context.IsWorldReady)
        {
            return;
        }
        if (e.Button == this.config.MenuKey)
        {
            this.Open();
            return;
        }
        if ((e.Button == SButton.MouseLeft || e.Button == SButton.ControllerA)
            && Game1.activeClickableMenu is GameMenu menu && !menu.invisible && menu.GetChildMenu() is null
            && this.Attach(menu) is { } here
            && here.Bounds.Contains(Game1.getMouseX(ui_scale: true), Game1.getMouseY(ui_scale: true)))
        {
            // The click is the mod's, so the game must not also take it for a tab of its own.
            this.helper.Input.Suppress(e.Button);
            this.Show(menu, here);
        }
    }

    private void OnRendered(object? sender, RenderedActiveMenuEventArgs e)
    {
        if (!Context.IsWorldReady || Game1.activeClickableMenu is not GameMenu menu || menu.invisible || this.Attach(menu) is not { } added)
        {
            return;
        }
        var b = e.SpriteBatch;
        var bounds = added.Bounds;
        var current = menu.currentTab < menu.pages.Count && menu.pages[menu.currentTab] == added.Page;
        var y = bounds.Y + (current ? 8 : 0);
        IClickableMenu.drawTextureBox(b, Game1.menuTexture, new Rectangle(0, 256, 60, 60), bounds.X, y, TabWidth, TabWidth, Color.White, drawShadow: false);
        this.icon ??= ItemRegistry.Create("(BC)130");
        this.icon.drawInMenu(b, new Vector2(bounds.X, y), 0.6f);
        if (bounds.Contains(Game1.getMouseX(), Game1.getMouseY()))
        {
            IClickableMenu.drawHoverText(b, "Vault", Game1.smallFont);
        }
        // The tab went over the pointer, which the menu had already drawn.
        menu.drawMouse(b);
    }
}
