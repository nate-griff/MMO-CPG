using System.Text.Json;

namespace MmoCpg.Stardew.Core;

/// <summary>
/// What the mod remembers about one delivery outside the save.
/// </summary>
/// <param name="ClaimId">For reconciling only, never for claiming again (SAFE-5).</param>
/// <param name="FarmId">The save folder name of the farm that ordered it.</param>
/// <param name="FullReturnSent">Everything was, or may have been, sent back to the vault. Its parcel never opens.</param>
/// <param name="Closed">The vault has given its final answer.</param>
public record DeliveryRecord(
    string SessionId,
    string ClaimId,
    string FarmId,
    VaultIdentity Vault,
    bool FullReturnSent = false,
    bool Closed = false);

/// <summary>
/// The delivery records, in a file outside every save. Each write replaces the
/// file whole, so a crash leaves the old list or the new one. Records are kept
/// after they close, because an older copy of a save can bring a parcel back.
/// </summary>
public sealed class DeliveryStore
{
    private readonly object gate = new();
    private readonly string path;

    public DeliveryStore(string path) => this.path = path;

    /// <summary>False when the file is there but cannot be read, so nothing new can be recorded.</summary>
    public bool CanRead
    {
        get
        {
            lock (this.gate)
            {
                return this.Read() is not null;
            }
        }
    }

    public DeliveryRecord? Find(string sessionId) => this.All().FirstOrDefault(r => r.SessionId == sessionId);

    /// <summary>Every record. Empty when the file cannot be read.</summary>
    public IReadOnlyList<DeliveryRecord> All()
    {
        lock (this.gate)
        {
            return this.Read() ?? new List<DeliveryRecord>();
        }
    }

    /// <summary>
    /// Adds or replaces a record. False when it is not on disk, and then nothing
    /// that depends on it may happen. Once a record says that everything was sent
    /// back it keeps saying so, whatever an older copy of it says.
    /// </summary>
    public bool TrySave(DeliveryRecord record)
    {
        lock (this.gate)
        {
            // An unreadable file is left as it is rather than written over.
            if (this.Read() is not { } records)
            {
                return false;
            }
            var sentBack = records.Any(r => r.SessionId == record.SessionId && r.FullReturnSent);
            records.RemoveAll(r => r.SessionId == record.SessionId);
            records.Add(record with { FullReturnSent = record.FullReturnSent || sentBack });
            try
            {
                if (Path.GetDirectoryName(Path.GetFullPath(this.path)) is { } folder)
                {
                    Directory.CreateDirectory(folder);
                }
                var temporary = this.path + ".tmp";
                using (var stream = new FileStream(temporary, FileMode.Create, FileAccess.Write))
                {
                    stream.Write(JsonSerializer.SerializeToUtf8Bytes(records));
                    stream.Flush(flushToDisk: true);
                }
                File.Move(temporary, this.path, overwrite: true);
                return true;
            }
            catch (Exception e) when (e is IOException or UnauthorizedAccessException)
            {
                return false;
            }
        }
    }

    private List<DeliveryRecord>? Read()
    {
        try
        {
            if (!File.Exists(this.path))
            {
                return Directory.Exists(this.path) ? null : new List<DeliveryRecord>();
            }
            var records = JsonSerializer.Deserialize<List<DeliveryRecord>>(File.ReadAllBytes(this.path));
            return records?.All(r => r is { SessionId: not null, ClaimId: not null, FarmId: not null, Vault: not null }) == true
                ? records
                : null;
        }
        catch (Exception e) when (e is IOException or UnauthorizedAccessException or JsonException)
        {
            return null;
        }
    }
}
