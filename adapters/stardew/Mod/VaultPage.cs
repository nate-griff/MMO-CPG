using System.Globalization;
using Microsoft.Xna.Framework;
using Microsoft.Xna.Framework.Graphics;
using MmoCpg.Stardew.Core;
using StardewModdingAPI;
using StardewValley;
using StardewValley.Menus;

namespace MmoCpg.Stardew;

/// <summary>
/// The mod's page of the game menu: a grid of item slots, the chosen item's
/// details and buttons beside it, and the vault balance below. It only draws and
/// passes presses on; what they do is the adapter's.
/// </summary>
internal sealed class VaultPage : IClickableMenu
{
    private const int Columns = 8;
    private const int Rows = 5;
    private const int Slot = 64;

    /// <summary>The size the game's toolbar draws items at, so they sit in a slot the same way here.</summary>
    private const float ItemScale = 0.8f;
    private const int ButtonHeight = 52;

    private enum View
    {
        Shop,
        Sell,
        Box,
        Delivery,
        Link,
        Help,
    }

    /// <summary>One filled slot of the grid.</summary>
    private sealed record Entry(Item? Icon, string Name, string[] Lines, bool Dimmed, (string Label, Action Press)[] Actions);

    private sealed record Button(Rectangle Bounds, string Label, Action Press, bool Active);

    private static readonly int[] Quantities = { 1, 5, 25, 100 };

    private readonly StardewAdapter adapter;
    private readonly SmapiGame game;
    private readonly Action<Func<CancellationToken, Task>> run;
    private readonly string menuKey;
    private readonly Dictionary<string, Item> icons = new();
    private readonly List<Button> buttons = new();
    private readonly DateTime opened = DateTime.UtcNow;

    private List<Entry> entries = new();
    private View view = View.Shop;
    private View beforeHelp = View.Shop;
    private int chosen;
    private int scroll;
    private int quantity = Quantities[0];
    /// <summary>The group the shop shows, or null for everything.</summary>
    private string? group;
    private string? code;
    private string? codeCopied;

    public VaultPage(
        int x, int y, int width, int height,
        StardewAdapter adapter, SmapiGame game, Action<Func<CancellationToken, Task>> run, string menuKey)
        : base(x, y, width, height)
    {
        this.adapter = adapter;
        this.game = game;
        this.run = run;
        this.menuKey = menuKey;
    }

    /// <summary>Asks the vault for what the page shows. Call when the page is turned to.</summary>
    public void Refresh()
    {
        if (this.adapter.Unavailable is null)
        {
            this.run(this.adapter.RefreshBalanceAsync);
            this.run(this.adapter.RefreshGoodsAsync);
        }
    }

    private int Left => this.xPositionOnScreen + 40;

    private int Right => this.xPositionOnScreen + this.width - 40;

    private int TabsTop => this.yPositionOnScreen + 104;

    private int GridTop => this.TabsTop + ButtonHeight + 16;

    private int GridBottom => this.GridTop + Rows * Slot;

    private int BottomRow => this.yPositionOnScreen + this.height - ButtonHeight - 32;

    private Rectangle Detail => new(this.Left + Columns * Slot + 20, this.GridTop, this.Right - this.Left - Columns * Slot - 20, this.BottomRow - 12 - this.GridTop);

    private Rectangle Cell(int cell) => new(this.Left + cell % Columns * Slot, this.GridTop + cell / Columns * Slot, Slot, Slot);

    private bool HasGrid => this.view is View.Shop or View.Sell or View.Box or View.Delivery;

    // ---- What is on the page ----

    /// <summary>Reads the adapter again and lays the page out. Drawing and clicking both start here.</summary>
    private void Layout()
    {
        // A link code meant for the player. Shown here, since the pop-up waits until the menu closes.
        if (this.game.LinkCode is { } fresh)
        {
            this.game.LinkCode = null;
            this.code = fresh;
            this.codeCopied = null;
            this.view = View.Link;
        }
        this.entries = this.adapter.Unavailable is null ? this.Entries() : new();
        this.chosen = Math.Clamp(this.chosen, 0, Math.Max(0, this.entries.Count - 1));
        this.scroll = Math.Clamp(this.scroll, 0, Math.Max(0, (this.entries.Count + Columns - 1) / Columns - Rows));
        this.LayoutButtons();
    }

    private List<Entry> Entries() => this.view switch
    {
        View.Shop => this.ShopEntries(),
        View.Sell => this.SellEntries(),
        View.Box => this.BoxEntries(),
        View.Delivery => this.DeliveryEntries(),
        _ => new(),
    };

    private List<Entry> ShopEntries() => this.adapter.Shop
        .Where(l => l.NativeItemId is not null && l.BuyPrice > 0)
        .Where(l => this.group is null || ShopGroups.Of(l.NativeItemId!) == this.group)
        .Select(l => new Entry(
            this.Icon(l.NativeItemId!),
            SmapiGame.NameOf(l.NativeItemId!),
            new[] { $"Buy: {l.BuyPrice} each", l.SellPrice > 0 ? $"Sells for {l.SellPrice}" : "The vault does not buy this back." },
            false,
            new (string, Action)[] { ($"Buy {this.quantity} for {this.quantity * l.BuyPrice}", () => this.Buy(l.Subcategory, this.quantity)) }))
        .ToList();

    /// <summary>The player's own inventory, to box a stack without holding it first.</summary>
    private List<Entry> SellEntries()
    {
        var list = new List<Entry>();
        for (var i = 0; i < Game1.player.Items.Count; i++)
        {
            if (Game1.player.Items[i] is not { } item)
            {
                continue;
            }
            var slot = i;
            var listing = this.adapter.Shop.FirstOrDefault(l => l.NativeItemId == item.QualifiedItemId && l.SellPrice > 0);
            list.Add(new Entry(
                item,
                item.DisplayName,
                listing is null
                    ? new[] { "The vault does not buy this." }
                    : new[] { $"{listing.SellPrice} each", $"{listing.SellPrice * item.Stack} for {item.Stack}", "It sells after you sleep." },
                listing is null,
                listing is null
                    ? Array.Empty<(string, Action)>()
                    : new (string, Action)[] { ("Box this stack", () => this.adapter.SellSlot(slot)) }));
        }
        return list;
    }

    private List<Entry> BoxEntries() => this.adapter.SellBox
        .Select(e =>
        {
            var canTake = this.adapter.CanTakeBack(e.Key);
            var state = canTake ? "Not saved yet." : this.adapter.WaitsForAnotherVault(e.Key)
                ? "Boxed for another vault or account."
                : "Waiting for the vault.";
            return new Entry(
                this.Icon(e.NativeItemId, e.Quantity),
                SmapiGame.NameOf(e.NativeItemId),
                new[] { $"{e.Quantity} boxed", state },
                false,
                canTake ? new (string, Action)[] { ("Take back", () => this.adapter.TakeBack(e.Key)) } : Array.Empty<(string, Action)>());
        })
        .ToList();

    /// <summary>What is bought and waiting in the vault, then what is in the parcels.</summary>
    private List<Entry> DeliveryEntries()
    {
        var list = new List<Entry>();
        foreach (var goods in this.adapter.Goods ?? Array.Empty<VaultItem>())
        {
            var name = goods.NativeItemId is { } id ? SmapiGame.NameOf(id) : goods.Subcategory;
            list.Add(new Entry(
                goods.NativeItemId is { } native ? this.Icon(native, goods.Quantity) : null,
                name,
                new[] { $"{goods.Quantity} in your vault", "Order delivery to get it." },
                false,
                Array.Empty<(string, Action)>()));
        }
        foreach (var parcel in this.adapter.Parcels)
        {
            foreach (var item in parcel.Items)
            {
                list.Add(new Entry(
                    this.Icon(item.NativeItemId, item.Quantity),
                    SmapiGame.NameOf(item.NativeItemId),
                    new[] { $"{item.Quantity} in a parcel", parcel.Sealed ? "Sealed for now." : "Ready to open." },
                    parcel.Sealed,
                    Array.Empty<(string, Action)>()));
            }
        }
        return list;
    }

    private Item Icon(string nativeItemId, long count = 1)
    {
        var key = $"{nativeItemId}*{count}";
        if (!this.icons.TryGetValue(key, out var item))
        {
            item = ItemRegistry.Create(nativeItemId, allowNull: true) ?? ItemRegistry.Create("(O)0");
            item.Stack = (int)Math.Clamp(count, 1, item.maximumStackSize());
            this.icons[key] = item;
        }
        return item;
    }

    private void Buy(string subcategory, int count)
    {
        // Called on the game thread for its checks; the rest runs off it.
        var buying = this.adapter.Buy(subcategory, count);
        this.run(async cancel =>
        {
            await buying.ConfigureAwait(false);
            await this.adapter.RefreshGoodsAsync(cancel).ConfigureAwait(false);
        });
    }

    private void Order()
    {
        var ordering = this.adapter.OrderDelivery();
        this.run(async cancel =>
        {
            await ordering.ConfigureAwait(false);
            await this.adapter.RefreshGoodsAsync(cancel).ConfigureAwait(false);
        });
    }

    private void Link()
    {
        // Read here, since the link itself runs off the game thread.
        var farmer = new LinkSubject(
            Game1.player.UniqueMultiplayerID.ToString(CultureInfo.InvariantCulture), Game1.player.Name);
        this.run(cancel => this.adapter.LinkAsync(farmer, c => Task.Delay(TimeSpan.FromSeconds(3), c), cancel));
    }

    private void CopyCode()
    {
        var copied = false;
        try
        {
            copied = DesktopClipboard.SetText(this.code!);
        }
        catch (Exception)
        {
            // No clipboard on this system. The code can still be read and typed.
        }
        this.codeCopied = copied ? "Link code copied." : "It could not be copied. Type it in by hand.";
    }

    private void Turn(View next)
    {
        if (next == View.Help && this.view != View.Help)
        {
            this.beforeHelp = this.view;
        }
        this.view = next;
        this.chosen = 0;
        this.scroll = 0;
        this.Refresh();
    }

    private void LayoutButtons()
    {
        this.buttons.Clear();
        var x = this.Left;
        foreach (var (label, target) in new[] { ("Shop", View.Shop), ("My items", View.Sell), ("Sell box", View.Box), ("Delivery", View.Delivery), ("Link", View.Link) })
        {
            var width = (int)Game1.smallFont.MeasureString(label).X + 32;
            this.buttons.Add(new Button(new Rectangle(x, this.TabsTop, width, ButtonHeight), label, () => this.Turn(target), this.view != target));
            x += width + 6;
        }
        this.buttons.Add(new Button(
            new Rectangle(this.Right - ButtonHeight, this.BottomRow, ButtonHeight, ButtonHeight), "?",
            () => this.Turn(this.view == View.Help ? this.beforeHelp : View.Help), true));

        if (this.adapter.Unavailable is not null)
        {
            return;
        }
        if (this.view == View.Link)
        {
            var label = this.adapter.HasOpenLinkCode ? "Show my link code again" : "Link to my vault";
            this.AddWide(this.GridTop, label, this.Link);
            if (this.code is not null && this.adapter.HasOpenLinkCode)
            {
                this.AddWide(this.GridTop + 180, "Copy code", this.CopyCode);
            }
            return;
        }
        if (this.view == View.Delivery)
        {
            var ready = this.adapter.Parcels.Count(p => !p.Sealed);
            var sealedCount = this.adapter.Parcels.Count(p => p.Sealed);
            var order = "Order delivery";
            // Short, so that it leaves room for the balance on the same row.
            var open = $"Open parcels ({ready} of {ready + sealedCount})";
            var orderWidth = (int)Game1.smallFont.MeasureString(order).X + 40;
            this.buttons.Add(new Button(new Rectangle(this.Left, this.BottomRow, orderWidth, ButtonHeight), order, this.Order, true));
            this.buttons.Add(new Button(
                new Rectangle(this.Left + orderWidth + 8, this.BottomRow, (int)Game1.smallFont.MeasureString(open).X + 40, ButtonHeight),
                open, this.adapter.OpenParcels, ready + sealedCount > 0));
        }
        if (this.view == View.Shop)
        {
            this.AddGroupPicker();
        }
        if (!this.HasGrid || this.entries.Count == 0)
        {
            return;
        }

        var detail = this.Detail;
        var y = detail.Bottom - ButtonHeight - 8;
        foreach (var (label, press) in this.entries[this.chosen].Actions.Reverse())
        {
            this.buttons.Add(new Button(new Rectangle(detail.X + 8, y, detail.Width - 16, ButtonHeight), label, press, true));
            y -= ButtonHeight + 6;
        }
        if (this.view == View.Shop)
        {
            var width = (detail.Width - 16) / Quantities.Length;
            for (var i = 0; i < Quantities.Length; i++)
            {
                var amount = Quantities[i];
                this.buttons.Add(new Button(
                    new Rectangle(detail.X + 8 + i * width, y, width - 4, ButtonHeight), amount.ToString(),
                    () => this.quantity = amount, this.quantity != amount));
            }
        }
    }

    /// <summary>Which group of the shop is showing, on the bottom row, with arrows either side.</summary>
    private void AddGroupPicker()
    {
        var label = this.group ?? "All goods";
        var width = (int)Game1.smallFont.MeasureString("Animal goods").X + 48;
        var x = this.Left;
        this.buttons.Add(new Button(new Rectangle(x, this.BottomRow, ButtonHeight, ButtonHeight), "<", () => this.ShowGroup(-1), true));
        x += ButtonHeight + 6;
        this.buttons.Add(new Button(new Rectangle(x, this.BottomRow, width, ButtonHeight), label, () => this.ShowGroup(1), true));
        x += width + 6;
        this.buttons.Add(new Button(new Rectangle(x, this.BottomRow, ButtonHeight, ButtonHeight), ">", () => this.ShowGroup(1), true));
    }

    private void ShowGroup(int by)
    {
        this.group = ShopGroups.Step(this.adapter.Shop, this.group, by);
        this.chosen = 0;
        this.scroll = 0;
    }

    private void AddWide(int y, string label, Action press)
    {
        var width = (int)Game1.smallFont.MeasureString(label).X + 48;
        this.buttons.Add(new Button(new Rectangle(this.Left, y, width, ButtonHeight), label, press, true));
    }

    // ---- Input ----

    public override void receiveLeftClick(int x, int y, bool playSound = true)
    {
        this.Layout();
        if (this.buttons.FirstOrDefault(b => b.Bounds.Contains(x, y)) is { } button)
        {
            if (button.Active)
            {
                Game1.playSound("smallSelect");
                button.Press();
            }
            return;
        }
        if (!this.HasGrid)
        {
            return;
        }
        for (var cell = 0; cell < Columns * Rows; cell++)
        {
            var index = this.scroll * Columns + cell;
            if (index < this.entries.Count && this.Cell(cell).Contains(x, y))
            {
                Game1.playSound("smallSelect");
                this.chosen = index;
                return;
            }
        }
    }

    public override void receiveScrollWheelAction(int direction)
    {
        this.scroll += direction > 0 ? -1 : 1;
        this.Layout();
    }

    // ---- Drawing ----

    public override void draw(SpriteBatch b)
    {
        this.Layout();
        this.DrawBalance(b);
        if (this.adapter.Unavailable is { } reason)
        {
            this.DrawParagraphs(b, new[] { reason });
            this.DrawButtons(b);
            return;
        }
        switch (this.view)
        {
            case View.Link:
                this.DrawLink(b);
                break;
            case View.Help:
                this.DrawParagraphs(b, this.Help());
                break;
            default:
                this.DrawGrid(b);
                break;
        }
        this.DrawMessage(b);
        // After the details box, which some of them sit on.
        this.DrawButtons(b);
        this.DrawTooltip(b);
    }

    private void DrawButtons(SpriteBatch b)
    {
        foreach (var button in this.buttons)
        {
            DrawButton(b, button);
        }
    }

    private void DrawBalance(SpriteBatch b)
    {
        var text = this.adapter.Balance is { } coins ? $"{coins} coins" : "Balance not known";
        // On the bottom row, left of the help button: the row of pages above has no room for a large balance.
        var size = Game1.smallFont.MeasureString(text);
        var x = this.Right - ButtonHeight - 16 - size.X;
        b.Draw(Game1.mouseCursors, new Vector2(x - 40, this.BottomRow + 8), new Rectangle(193, 373, 9, 10), Color.White, 0f, Vector2.Zero, 3.5f, SpriteEffects.None, 0.9f);
        Utility.drawTextWithShadow(b, text, Game1.smallFont, new Vector2(x, this.BottomRow + 12), Game1.textColor);
    }

    private static void DrawButton(SpriteBatch b, Button button)
    {
        var hover = button.Active && button.Bounds.Contains(Game1.getMouseX(), Game1.getMouseY());
        drawTextureBox(
            b, Game1.mouseCursors, new Rectangle(432, 439, 9, 9),
            button.Bounds.X, button.Bounds.Y, button.Bounds.Width, button.Bounds.Height,
            hover ? Color.Wheat : button.Active ? Color.White : Color.Gray * 0.8f, 4f, drawShadow: false);
        var size = Game1.smallFont.MeasureString(button.Label);
        Utility.drawTextWithShadow(
            b, button.Label, Game1.smallFont,
            new Vector2(button.Bounds.Center.X - size.X / 2, button.Bounds.Center.Y - size.Y / 2 + 2), Game1.textColor);
    }

    private void DrawGrid(SpriteBatch b)
    {
        for (var cell = 0; cell < Columns * Rows; cell++)
        {
            var at = this.Cell(cell);
            var index = this.scroll * Columns + cell;
            var picked = index == this.chosen && index < this.entries.Count;
            b.Draw(Game1.menuTexture, at, Game1.getSourceRectForStandardTileSheet(Game1.menuTexture, picked ? 56 : 10), Color.White);
            if (index >= this.entries.Count || this.entries[index].Icon is not { } item)
            {
                continue;
            }
            item.drawInMenu(
                b, new Vector2(at.X, at.Y), ItemScale, this.entries[index].Dimmed ? 0.4f : 1f, 0.88f,
                StackDrawType.Draw, Color.White, drawShadow: true);
        }

        var rows = (this.entries.Count + Columns - 1) / Columns;
        if (rows > Rows)
        {
            var more = $"Scroll for more ({this.scroll + 1} of {rows - Rows + 1})";
            Utility.drawTextWithShadow(b, more, Game1.tinyFont, new Vector2(this.Left, this.GridBottom + 4), Game1.textColor);
        }

        var detail = this.Detail;
        drawTextureBox(b, detail.X, detail.Y, detail.Width, detail.Height, Color.White);
        if (this.entries.Count == 0)
        {
            DrawWrapped(b, this.NothingHere(), detail.X + 20, detail.Y + 20, detail.Width - 40);
            return;
        }
        var entry = this.entries[this.chosen];
        var y = DrawWrapped(b, entry.Name, detail.X + 20, detail.Y + 20, detail.Width - 40) + 8;
        foreach (var line in entry.Lines)
        {
            y = DrawWrapped(b, line, detail.X + 20, y, detail.Width - 40);
        }
    }

    private string NothingHere() => this.view switch
    {
        View.Shop => this.adapter.Shop.Count == 0 ? "The price list has not arrived yet." : "Nothing in this group is for sale.",
        View.Sell => "You are not carrying anything.",
        View.Box => "The sell box is empty.",
        _ => this.adapter.Goods is null ? "Your vault has not said what is waiting." : "Nothing is waiting or in a parcel.",
    };

    private void DrawLink(SpriteBatch b)
    {
        if (this.code is not null && this.adapter.HasOpenLinkCode)
        {
            DrawWrapped(b, "Enter this code on your vault's dashboard:", this.Left, this.GridTop + 76, this.Right - this.Left);
            Utility.drawTextWithShadow(b, this.code, Game1.dialogueFont, new Vector2(this.Left, this.GridTop + 116), Game1.textColor);
            if (this.codeCopied is { } copied)
            {
                DrawWrapped(b, copied, this.Left, this.GridTop + 244, this.Right - this.Left);
            }
            return;
        }
        DrawWrapped(
            b, "Linking connects this game to your vault. You get a code to approve on the vault's website.",
            this.Left, this.GridTop + 76, this.Right - this.Left);
    }

    private IEnumerable<string> Help() => new[]
    {
        $"Your vault holds items and coins outside any one game. Open this page from the game menu or with {this.menuKey}.",
        "Shop: choose a group with the arrows, pick an item and how many, then buy it into your vault. Delivery brings it to your farm.",
        "My items: pick a stack you carry and box it. It sells after you sleep; quit without sleeping and you keep it.",
        "Sell box: what is waiting to sell. A stack can be taken back until the game saves.",
        "Delivery: order what is in your vault. It arrives as a parcel after you sleep, and you open it here.",
        "Link: connect this game to your vault.",
    };

    private void DrawParagraphs(SpriteBatch b, IEnumerable<string> paragraphs)
    {
        var y = this.GridTop;
        foreach (var paragraph in paragraphs)
        {
            y = DrawWrapped(b, paragraph, this.Left, y, this.Right - this.Left) + 6;
        }
    }

    /// <summary>The last thing the mod said, since the game's pop-ups are hidden under the menu.</summary>
    private void DrawMessage(SpriteBatch b)
    {
        if (this.view == View.Help || this.view == View.Link && this.code is not null && this.adapter.HasOpenLinkCode)
        {
            return;
        }
        if (this.game.LastTold is not { } told || told.At < this.opened)
        {
            return;
        }
        DrawWrapped(b, told.Text, this.Left, this.GridBottom + 28, Columns * Slot);
    }

    private void DrawTooltip(SpriteBatch b)
    {
        if (!this.HasGrid)
        {
            return;
        }
        for (var cell = 0; cell < Columns * Rows; cell++)
        {
            var index = this.scroll * Columns + cell;
            if (index < this.entries.Count && this.Cell(cell).Contains(Game1.getMouseX(), Game1.getMouseY()))
            {
                var entry = this.entries[index];
                drawHoverText(b, entry.Name + "\n" + string.Join("\n", entry.Lines), Game1.smallFont);
                return;
            }
        }
    }

    /// <summary>Draws text wrapped to a width and returns where the next line would go.</summary>
    private static int DrawWrapped(SpriteBatch b, string text, int x, int y, int width)
    {
        var wrapped = Game1.parseText(text, Game1.smallFont, width);
        Utility.drawTextWithShadow(b, wrapped, Game1.smallFont, new Vector2(x, y), Game1.textColor);
        return y + (int)Game1.smallFont.MeasureString(wrapped).Y;
    }
}
