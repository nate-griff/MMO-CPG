using System.Diagnostics.CodeAnalysis;

namespace MmoCpg.Stardew.Core;

/// <summary>A stack the player wants to sell, as the game describes it.</summary>
public record SellCandidate(string NativeItemId, int Quantity, int Quality, bool HasModData, bool HasCustomName, bool IsPreserved);

/// <summary>
/// One stack in the sell box. The key and the quantity go to the vault together,
/// so a retry is always the same request (CON-8).
/// </summary>
/// <param name="Vault">The vault and account the stack was boxed for.</param>
/// <param name="Refused">The vault turned it down. It is never sent again and goes back to the player.</param>
public record SellEntry(string Key, string NativeItemId, int Quantity, VaultIdentity Vault, bool Refused = false);

/// <summary>What one attempt to send the sell box came to.</summary>
/// <param name="Sold">How many stacks the vault paid for.</param>
/// <param name="Refused">How many stacks the vault turned down.</param>
/// <param name="VaultTooOld">The vault answers but does not honour request keys, so nothing was sent (PLAT-5).</param>
/// <param name="Unauthorized">The vault no longer accepts the link.</param>
/// <param name="ForAnotherVault">How many saved stacks were boxed for a vault or account that is not linked now.</param>
public record SellReport(int Sold, int Refused, bool VaultTooOld = false, bool Unauthorized = false, int ForAnotherVault = 0);

/// <summary>
/// The stacks waiting to be sold on one farm.
///
/// A stack is sent only once a finished save holds it. Until then, quitting
/// gives the player the stack back, so telling the vault would copy it. The
/// caller keeps the save data in step with <see cref="Entries"/>, and calls
/// <see cref="BeginSave"/> and <see cref="CompleteSave"/> around the game's save.
///
/// <see cref="FlushAsync"/> may run off the game thread. Nothing else here makes
/// a network call, and only <see cref="Return"/> touches the game.
/// </summary>
public sealed class SellOutbox
{
    private readonly object gate = new();
    private readonly SemaphoreSlim flushing = new(1, 1);
    private readonly List<SellEntry> entries;

    /// <summary>Keys that a finished save holds.</summary>
    private readonly HashSet<string> saved;

    private HashSet<string> saving = new();

    /// <param name="loaded">The sell box as the loaded save holds it.</param>
    /// <param name="savedKeys">
    /// For a farmhand, the keys the host's last finished save holds: what was
    /// loaded may be newer than that. Null when all that was loaded is on disk.
    /// </param>
    public SellOutbox(IEnumerable<SellEntry>? loaded = null, IEnumerable<string>? savedKeys = null)
    {
        this.entries = loaded?.ToList() ?? new();
        this.saved = (savedKeys ?? this.entries.Select(e => e.Key)).ToHashSet();
    }

    /// <summary>A farmhand's: the host's save holds these, so they may now be sent.</summary>
    public void Confirm(IEnumerable<string> savedKeys)
    {
        lock (this.gate)
        {
            this.saved.UnionWith(savedKeys);
        }
    }

    /// <summary>A copy of the box, to show and to write to the save.</summary>
    public IReadOnlyList<SellEntry> Entries
    {
        get
        {
            lock (this.gate)
            {
                return this.entries.ToList();
            }
        }
    }

    /// <summary>
    /// Whether the player may take this stack out again: it was refused, or no
    /// save has held it yet and so it has never been sent.
    /// </summary>
    public bool CanTakeBack(string key)
    {
        lock (this.gate)
        {
            return this.entries.Find(e => e.Key == key) is { } entry && this.CanTakeBack(entry);
        }
    }

    /// <summary>
    /// Puts a stack in the box. The caller removes it from the inventory when
    /// this returns true, before anything else can happen.
    /// </summary>
    public bool TryAdd(
        SellCandidate candidate,
        IReadOnlyList<ShopListing> shop,
        VaultIdentity? vault,
        [NotNullWhen(true)] out SellEntry? entry,
        [NotNullWhen(false)] out string? refusal)
    {
        entry = null;
        refusal = Refusal(candidate, shop, vault);
        if (refusal is not null)
        {
            return false;
        }
        entry = new SellEntry(NewKey(), candidate.NativeItemId, candidate.Quantity, vault!);
        lock (this.gate)
        {
            this.entries.Add(entry);
        }
        return true;
    }

    /// <summary>
    /// Takes a stack out of the box and back into the game.
    /// </summary>
    /// <param name="give">Gives this many of an item and returns how many arrived.</param>
    /// <returns>How many arrived. What did not fit stays in the box.</returns>
    public int Return(string key, Func<string, int, int> give)
    {
        lock (this.gate)
        {
            var index = this.entries.FindIndex(e => e.Key == key);
            if (index < 0 || !this.CanTakeBack(this.entries[index]))
            {
                return 0;
            }
            var entry = this.entries[index];
            var added = Math.Clamp(give(entry.NativeItemId, entry.Quantity), 0, entry.Quantity);
            if (added >= entry.Quantity)
            {
                this.entries.RemoveAt(index);
            }
            else if (added > 0)
            {
                // A smaller stack is a different request, so it needs its own key.
                this.entries[index] = entry with { Key = NewKey(), Quantity = entry.Quantity - added };
            }
            return added;
        }
    }

    /// <summary>Call when the game starts saving, before writing the box to the save.</summary>
    public void BeginSave()
    {
        lock (this.gate)
        {
            this.saving = this.entries.Select(e => e.Key).ToHashSet();
        }
    }

    /// <summary>Call when the save is on disk. What it holds may now be sent.</summary>
    public void CompleteSave()
    {
        lock (this.gate)
        {
            this.saved.UnionWith(this.saving);
            this.saving = new();
        }
    }

    /// <summary>
    /// Sends every saved stack that belongs to the linked account. A sold stack
    /// leaves the box, a refused one is marked, and anything else stays with its
    /// key for next time.
    /// </summary>
    /// <param name="linked">The vault and account linked at the moment it is asked.</param>
    public async Task<SellReport> FlushAsync(IVaultClient vault, Func<VaultIdentity?> linked, CancellationToken cancel = default)
    {
        await this.flushing.WaitAsync(cancel).ConfigureAwait(false);
        try
        {
            var report = new SellReport(0, 0);
            List<SellEntry> waiting;
            lock (this.gate)
            {
                waiting = this.entries.Where(e => !e.Refused && this.saved.Contains(e.Key)).ToList();
            }
            foreach (var entry in waiting)
            {
                if (!entry.Vault.Matches(linked()))
                {
                    report = report with { ForAnotherVault = report.ForAnotherVault + 1 };
                    continue;
                }
                if (!vault.SupportsRequestKeys)
                {
                    var probe = await vault.GetShop(cancel).ConfigureAwait(false);
                    if (!vault.SupportsRequestKeys)
                    {
                        return report with { VaultTooOld = probe.Outcome == VaultOutcome.Ok };
                    }
                    if (!entry.Vault.Matches(linked()))
                    {
                        continue;
                    }
                }
                var result = await vault.SellDirect(entry.NativeItemId, entry.Quantity, entry.Key, cancel).ConfigureAwait(false);
                switch (result.Outcome)
                {
                    case VaultOutcome.Ok:
                        this.Replace(entry, null);
                        report = report with { Sold = report.Sold + 1 };
                        break;
                    case VaultOutcome.Refused:
                        this.Replace(entry, entry with { Refused = true });
                        report = report with { Refused = report.Refused + 1 };
                        break;
                    case VaultOutcome.Unauthorized:
                        return report with { Unauthorized = true };
                    case VaultOutcome.NoAnswer:
                        // The vault is unreachable. The rest can wait with this one.
                        return report;
                }
            }
            return report;
        }
        finally
        {
            this.flushing.Release();
        }
    }

    private static string? Refusal(SellCandidate candidate, IReadOnlyList<ShopListing> shop, VaultIdentity? vault)
    {
        if (vault is null)
        {
            return "Link to your vault first.";
        }
        if (candidate.Quantity <= 0)
        {
            return "There is nothing to sell.";
        }
        if (!shop.Any(l => l.NativeItemId == candidate.NativeItemId && l.SellPrice > 0))
        {
            return "The vault does not buy this.";
        }
        if (candidate.Quality > 0)
        {
            return "Only normal quality can be sold.";
        }
        if (candidate.HasModData || candidate.HasCustomName || candidate.IsPreserved)
        {
            return "This stack carries details the vault cannot keep.";
        }
        return null;
    }

    private static string NewKey() => Guid.NewGuid().ToString("N");

    private bool CanTakeBack(SellEntry entry) =>
        entry.Refused || (!this.saved.Contains(entry.Key) && !this.saving.Contains(entry.Key));

    private void Replace(SellEntry entry, SellEntry? with)
    {
        lock (this.gate)
        {
            var index = this.entries.FindIndex(e => e.Key == entry.Key);
            if (index < 0)
            {
                return;
            }
            if (with is null)
            {
                this.entries.RemoveAt(index);
            }
            else
            {
                this.entries[index] = with;
            }
        }
    }
}
