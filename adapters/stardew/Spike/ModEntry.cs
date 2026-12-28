using StardewModdingAPI;
using StardewModdingAPI.Events;
using StardewValley;

namespace MmoCpg.StardewSpike;

/// <summary>
/// The save checks of Task S in the Stardew adapter plan. The mod only watches and logs:
/// the player sleeps, quits to title and loads by hand. It writes two small marks into a
/// farm's save, and only after "spike start" on that farm.
/// </summary>
public sealed class ModEntry : Mod
{
    private const string NotesKey = "spike-notes"; // kept outside every save
    private const string SavingKey = "saving-mark";
    private const string MidDayKey = "midday-mark";

    private const string Kept = "1a: data written at Saving is in that save";
    private const string Gone = "1b: unsaved data is gone after quit to title";
    private const string AfterFile = "2: Saved fires after the file is written";
    private const string SameFolder = "3a: one farm keeps its folder name";
    private const string OtherFolder = "3b: two farms have different folder names";
    private const string CropIds = "4: crop ids";
    private const string Mods = "5: installed mods";

    private static readonly string[] Checks = { Kept, Gone, AfterFile, SameFolder, OtherFolder, CropIds, Mods };

    private static readonly (string Id, string Name)[] Crops =
    {
        ("(O)24", "Parsnip"), ("(O)190", "Cauliflower"), ("(O)192", "Potato"), ("(O)262", "Wheat"),
        ("(O)276", "Pumpkin"), ("(O)284", "Beet"), ("(O)Carrot", "Carrot")
    };

    private Notes notes = new();

    /// <summary>The mid-day mark set since the game was started, to tell quit to title from a restart.</summary>
    private string? markThisRun;

    public override void Entry(IModHelper helper)
    {
        this.notes = helper.Data.ReadGlobalData<Notes>(NotesKey) ?? new Notes();
        helper.Events.GameLoop.SaveLoaded += this.OnSaveLoaded;
        helper.Events.GameLoop.Saving += this.OnSaving;
        helper.Events.GameLoop.Saved += this.OnSaved;
        helper.ConsoleCommands.Add(
            "spike",
            "Save checks, for a throwaway farm only.\n" +
            "  spike start   use the loaded farm for the checks (writes marks into its save)\n" +
            "  spike mark    write a mark now, then quit to title without sleeping\n" +
            "  spike ids     check the crop ids\n" +
            "  spike mods    list the installed mods\n" +
            "  spike report  show the results so far\n" +
            "  spike reset   forget all results (do this after restoring a save copy)",
            this.OnCommand);
    }

    private void OnSaveLoaded(object? sender, SaveLoadedEventArgs e)
    {
        if (!Context.IsMainPlayer)
            return;

        string id = Game1.uniqueIDForThisGame.ToString();
        string folder = Constants.SaveFolderName!;
        if (this.notes.Farms.TryGetValue(id, out FarmNotes? farm))
        {
            this.Record(SameFolder, farm.Folder == folder, $"first seen as '{farm.Folder}', now '{folder}'");
        }
        else
        {
            if (this.notes.Farms.Count > 0)
            {
                bool taken = this.notes.Farms.Values.Any(other => other.Folder == folder);
                this.Record(OtherFolder, !taken, $"new farm uses '{folder}'" + (taken ? ", which another farm used" : ""));
            }
            farm = this.CurrentFarm();
        }
        this.Monitor.Log($"Farm '{Game1.player.farmName.Value}', save folder '{folder}'.", LogLevel.Info);

        if (!farm.Started)
        {
            this.Monitor.Log("Nothing is written to this save. Type 'spike start' if it is a throwaway farm.", LogLevel.Info);
            return;
        }

        if (farm.SavingMark is not null)
        {
            string? found = this.Helper.Data.ReadSaveData<Mark>(SavingKey)?.Token;
            this.Record(Kept, found == farm.SavingMark, $"expected {Short(farm.SavingMark)}, the loaded save has {Short(found)}");
        }

        if (farm.UnsavedMark is not null)
        {
            bool inGame = this.Helper.Data.ReadSaveData<Mark>(MidDayKey)?.Token == farm.UnsavedMark;
            bool onDisk = ReadSaveFile()?.Contains(farm.UnsavedMark) == true;
            if (inGame || onDisk)
                this.Record(Gone, false, $"the unsaved mark survived (loaded game: {inGame}, save file: {onDisk})");
            else if (farm.UnsavedMark == this.markThisRun)
                this.Record(Gone, true, "the unsaved mark is not in the loaded game or the save file");
            else
                this.Monitor.Log("Check 1b not counted: the game was closed after 'spike mark'. Run it again and only quit to title.", LogLevel.Warn);

            farm.UnsavedMark = null;
            this.SaveNotes();
        }
    }

    private void OnSaving(object? sender, SavingEventArgs e)
    {
        if (!Context.IsMainPlayer || !this.CurrentFarm().Started)
            return;

        FarmNotes farm = this.CurrentFarm();
        if (farm.UnsavedMark is not null)
        {
            farm.UnsavedMark = null;
            this.Monitor.Log("You slept, so the mark is saved too. For check 1b, type 'spike mark' again and quit without sleeping.", LogLevel.Warn);
        }
        farm.SavingMark = Guid.NewGuid().ToString("N");
        this.Helper.Data.WriteSaveData(SavingKey, new Mark { Token = farm.SavingMark });
        this.SaveNotes();
    }

    private void OnSaved(object? sender, SavedEventArgs e)
    {
        if (!Context.IsMainPlayer || !this.CurrentFarm().Started)
            return;

        string? token = this.CurrentFarm().SavingMark;
        if (token is null)
            return;

        string? text = ReadSaveFile();
        if (text is null)
            this.Record(AfterFile, false, $"no save file for '{Constants.SaveFolderName}' when Saved fired");
        else if (text.Contains(token))
            this.Record(AfterFile, true, "the save file already held today's mark when Saved fired");
        else if (!text.TrimStart().StartsWith('<'))
            this.Monitor.Log("Check 2 cannot run: the save file is not plain XML. Turn save compression off and sleep again.", LogLevel.Warn);
        else
            this.Record(AfterFile, false, "the save file did not hold today's mark when Saved fired");
    }

    private void OnCommand(string command, string[] args)
    {
        switch (args.FirstOrDefault()?.ToLowerInvariant())
        {
            case "start":
                this.Start();
                break;
            case "mark":
                this.SetMidDayMark();
                break;
            case "ids":
                this.CheckCropIds();
                break;
            case "mods":
                this.ListMods();
                break;
            case "report":
                this.Report();
                break;
            case "reset":
                this.notes = new Notes();
                this.markThisRun = null;
                this.SaveNotes();
                this.Monitor.Log("All results forgotten. Type 'spike start' again on the throwaway farm.", LogLevel.Info);
                break;
            default:
                this.Monitor.Log("Type 'help spike' for the list.", LogLevel.Info);
                break;
        }
    }

    private void Start()
    {
        if (!Context.IsWorldReady || !Context.IsMainPlayer || Context.IsMultiplayer)
        {
            this.Monitor.Log("Load a singleplayer throwaway farm first.", LogLevel.Warn);
            return;
        }

        this.CurrentFarm().Started = true;
        this.SaveNotes();
        this.Monitor.Log($"Using farm '{Game1.player.farmName.Value}' as a throwaway. Now sleep once.", LogLevel.Alert);
    }

    private void SetMidDayMark()
    {
        if (!Context.IsWorldReady || !Context.IsMainPlayer || !this.CurrentFarm().Started)
        {
            this.Monitor.Log("Load the farm and type 'spike start' first.", LogLevel.Warn);
            return;
        }

        string token = Guid.NewGuid().ToString("N");
        this.Helper.Data.WriteSaveData(MidDayKey, new Mark { Token = token });
        if (this.Helper.Data.ReadSaveData<Mark>(MidDayKey)?.Token != token)
        {
            this.Monitor.Log("The mark could not be read back, so check 1b cannot run.", LogLevel.Error);
            return;
        }

        this.CurrentFarm().UnsavedMark = token;
        this.markThisRun = token;
        this.SaveNotes();
        this.Monitor.Log("Mark set. Do not sleep: exit to title now, then load this farm again.", LogLevel.Alert);
    }

    private void CheckCropIds()
    {
        List<string> wrong = new();
        foreach ((string id, string name) in Crops)
        {
            var data = ItemRegistry.GetData(id);
            string? stackId = data is null ? null : ItemRegistry.Create(id).QualifiedItemId;
            this.Monitor.Log($"{id}: name '{data?.InternalName ?? "not found"}', shown as '{data?.DisplayName}', a stack says {stackId}", LogLevel.Info);
            if (data?.InternalName == name && stackId == id)
                continue;

            string found = string.Join(", ", Game1.objectData.Where(pair => pair.Value.Name == name).Select(pair => "(O)" + pair.Key));
            wrong.Add($"{name} is not {id} (ids with that name: {(found.Length > 0 ? found : "none")})");
        }

        this.Record(CropIds, wrong.Count == 0, wrong.Count == 0 ? $"all {Crops.Length} ids are as expected" : string.Join("; ", wrong));
    }

    private void ListMods()
    {
        var mods = this.Helper.ModRegistry.GetAll()
            .Select(mod => $"{mod.Manifest.UniqueID} {mod.Manifest.Version} ({mod.Manifest.Name})")
            .OrderBy(line => line)
            .ToList();
        this.Add(Mods, "INFO", string.Join("; ", mods));
        this.Monitor.Log($"{mods.Count} mods loaded:\n  " + string.Join("\n  ", mods), LogLevel.Info);
        this.Monitor.Log("The mod cannot tell which of these save mid-day. Check each one you did not expect.", LogLevel.Info);
    }

    private void Report()
    {
        this.Monitor.Log("Save check results:", LogLevel.Info);
        foreach (string check in Checks)
        {
            var results = this.notes.Results.Where(result => result.Check == check).ToList();
            // one failure counts, even if a later run passed
            Result? shown = results.LastOrDefault(result => result.Verdict == "FAIL") ?? results.LastOrDefault();
            this.Monitor.Log(
                shown is null ? $"  NOT RUN  {check}" : $"  {shown.Verdict}  {check}: {shown.Detail}",
                shown?.Verdict == "FAIL" ? LogLevel.Error : LogLevel.Info);
        }
    }

    private void Record(string check, bool pass, string detail)
    {
        this.Add(check, pass ? "PASS" : "FAIL", detail);
        this.Monitor.Log($"{(pass ? "PASS" : "FAIL")}  check {check}: {detail}", pass ? LogLevel.Alert : LogLevel.Error);
    }

    private void Add(string check, string verdict, string detail)
    {
        this.notes.Results.Add(new Result { Check = check, Verdict = verdict, Detail = detail });
        this.SaveNotes();
    }

    private FarmNotes CurrentFarm()
    {
        string id = Game1.uniqueIDForThisGame.ToString();
        if (!this.notes.Farms.TryGetValue(id, out FarmNotes? farm))
        {
            farm = new FarmNotes { Folder = Constants.SaveFolderName! };
            this.notes.Farms[id] = farm;
            this.SaveNotes();
        }
        return farm;
    }

    private void SaveNotes()
    {
        this.Helper.Data.WriteGlobalData(NotesKey, this.notes);
    }

    /// <summary>The loaded farm's save file, or null if it is not on disk.</summary>
    private static string? ReadSaveFile()
    {
        // CurrentSavePath is null until the farm has a folder on disk
        if (Constants.CurrentSavePath is not { } folder)
            return null;

        string path = Path.Combine(folder, Constants.SaveFolderName!);
        return File.Exists(path) ? File.ReadAllText(path) : null;
    }

    private static string Short(string? token)
    {
        return token is null ? "nothing" : token[..8];
    }

    public sealed class Mark
    {
        public string Token { get; set; } = "";
    }

    public sealed class Notes
    {
        public Dictionary<string, FarmNotes> Farms { get; set; } = new();
        public List<Result> Results { get; set; } = new();
    }

    public sealed class FarmNotes
    {
        public string Folder { get; set; } = "";
        public bool Started { get; set; }
        public string? SavingMark { get; set; }
        public string? UnsavedMark { get; set; }
    }

    public sealed class Result
    {
        public string Check { get; set; } = "";
        public string Verdict { get; set; } = "";
        public string Detail { get; set; } = "";
    }
}
