using MmoCpg.Stardew.Core;
using StardewModdingAPI;
using StardewModdingAPI.Events;
using StardewValley;

namespace MmoCpg.Stardew;

/// <summary>Connects <see cref="StardewAdapter"/> to SMAPI's events.</summary>
public sealed class ModEntry : Mod
{
    private static readonly TimeSpan SyncEvery = TimeSpan.FromSeconds(60);

    private readonly CancellationTokenSource stop = new();
    private ModConfig config = new();
    private SmapiGame game = null!;
    private StardewAdapter adapter = null!;
    private VaultClient client = null!;
    private Timer? timer;

    public override void Entry(IModHelper helper)
    {
        this.config = helper.ReadConfig<ModConfig>();

        // Outside every save and the Mods folder (AUTH-3).
        var settings = helper.Data.ReadGlobalData<VaultSettings>(SmapiGame.SettingsKey) ?? new VaultSettings();
        settings.BaseUrl = this.config.VaultUrl;
        settings.DropStaleToken();
        helper.Data.WriteGlobalData(SmapiGame.SettingsKey, settings);

        this.game = new SmapiGame(helper, this.Monitor);
        this.client = new VaultClient(settings);
        // Outside the saves and the Mods folder, so that an older save or a mod
        // update cannot take the records with it.
        var deliveries = new DeliveryStore(Path.Combine(Constants.DataPath, "MmoCpg", "deliveries.json"));
        var checker = this.config.Checker
            ? new HandRunChecker(
                Path.Combine(Constants.DataPath, "MmoCpg", "checks"),
                $"Stardew Valley {Game1.version}, SMAPI {Constants.ApiVersion}, mod {this.ModManifest.Version}",
                line => this.Monitor.Log(line, LogLevel.Info))
            : null;
        if (checker is not null)
        {
            this.Monitor.Log($"Watching play. The check report is at {checker.ReportPath}", LogLevel.Info);
        }
        this.adapter = new StardewAdapter(
            this.game, this.client, settings, deliveries, this.config.RefuseBesideMods, checker: checker);
        _ = new VaultTabs(helper, this.adapter, this.game, this.Run, this.config);
        this.timer = new Timer(_ => this.Run(this.adapter.SyncAsync), null, SyncEvery, SyncEvery);
        // Before any farm loads, to learn which mods the vault allows.
        this.Run(this.adapter.SyncAsync);

        // In split screen every screen raises these, and only the first one is the adapter's.
        helper.Events.GameLoop.SaveLoaded += (_, _) =>
        {
            if (Context.ScreenId != 0)
            {
                return;
            }
            var mods = helper.ModRegistry.GetAll().Select(m => m.Manifest.UniqueID).ToList();
            this.adapter.OnSaveLoaded(this.FarmId(), this.game.ReadSaveData(), mods);
            this.Run(this.adapter.SyncAsync);
        };
        helper.Events.GameLoop.Saving += (_, _) =>
        {
            if (Context.ScreenId == 0)
            {
                this.adapter.OnSaving();
            }
        };
        helper.Events.GameLoop.Saved += (_, _) =>
        {
            if (Context.ScreenId != 0)
            {
                return;
            }
            this.adapter.OnSaved();
            this.Run(this.adapter.SyncAsync);
        };
        helper.Events.GameLoop.ReturnedToTitle += (_, _) =>
        {
            if (Context.ScreenId != 0)
            {
                return;
            }
            var closing = this.adapter.OnReturnedToTitle();
            this.Run(async cancel =>
            {
                await closing;
                // So that the next load has the vault's latest answer on mods.
                await this.adapter.SyncAsync(cancel);
            });
        };
        helper.Events.Multiplayer.ModMessageReceived += this.OnMessage;
        helper.Events.GameLoop.UpdateTicked += (_, _) =>
        {
            if (Context.ScreenId == 0)
            {
                this.OnTick();
            }
        };
    }

    /// <summary>What the delivery records call the loaded farm.</summary>
    private string FarmId() => Context.IsMainPlayer
        ? Constants.SaveFolderName!
        // A farmhand has no save folder: the farm is another computer's.
        : $"coop-{Game1.uniqueIDForThisGame}-{Game1.player.UniqueMultiplayerID}";

    private void OnMessage(object? sender, ModMessageReceivedEventArgs e)
    {
        if (e.FromModID != this.ModManifest.UniqueID || Context.ScreenId != 0 || !Context.IsWorldReady)
        {
            return;
        }
        if (e.Type == SmapiGame.AskMessage && Context.IsMainPlayer)
        {
            this.adapter.OnFarmhandAsked(e.FromPlayerID);
        }
        else if (e.Type == SmapiGame.StateMessage
            && !Context.IsMainPlayer
            && e.FromPlayerID == Game1.MasterPlayer.UniqueMultiplayerID
            && this.adapter.OnHostState(e.ReadAs<HostState>()))
        {
            this.Run(this.adapter.SyncAsync);
        }
    }

    protected override void Dispose(bool disposing)
    {
        if (disposing)
        {
            this.stop.Cancel();
            this.timer?.Dispose();
            this.client?.Dispose();
        }
        base.Dispose(disposing);
    }

    private void OnTick()
    {
        this.adapter.Tick();
    }

    /// <summary>Runs vault work off the game thread (THR-1).</summary>
    private void Run(Func<CancellationToken, Task> work) => Task.Run(async () =>
    {
        try
        {
            await work(this.stop.Token);
        }
        catch (OperationCanceledException)
        {
        }
        catch (Exception e)
        {
            this.Monitor.Log($"Vault work failed: {e}", LogLevel.Error);
        }
    });
}
