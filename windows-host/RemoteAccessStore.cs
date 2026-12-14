using System.Security.Cryptography;
using System.Text;
using System.Text.Json;

namespace PocketFit.Hosting;

// インターネットモード（設計書 3.3）：遠隔接続用 PIN の保存とロック状態。
// PIN は平文保存せず、ソルト付き PBKDF2-HMAC-SHA256 でハッシュ化して保存する
// （設計書は「Argon2id などで保護」としているが、追加の依存関係なしで使える
// .NET 標準の PBKDF2 を採用する。6桁 PIN に対する総当たりには失敗回数制限も併用する）。
// ロック状態はファイルに保存し、ホスト再起動後も維持する。
// HostOptions（public）のパラメーター型になるため public にする。
public enum PinVerifyStatus
{
    Succeeded,
    InvalidPin,
    Locked,
    NoPin
}

public sealed record PinVerifyResult(PinVerifyStatus Status, int FailureCount, bool JustLocked);

public sealed class RemoteAccessStore
{
    public const int MaxPinFailures = 5;
    private const int Pbkdf2Iterations = 600_000;
    private const int MaxPbkdf2Iterations = 5_000_000;
    private const int SaltBytes = 16;
    private const int HashBytes = 32;

    private sealed record State(string? PinHash, int FailureCount, bool Locked, DateTimeOffset? LockedAt);

    private readonly string path;
    private readonly bool adminOnlyAcl;
    private readonly object gate = new();
    private State state;

    public RemoteAccessStore(string directory, bool adminOnlyAcl = false)
    {
        path = Path.Combine(directory, "remote-access.json");
        this.adminOnlyAcl = adminOnlyAcl;
        state = Load();
    }

    public bool HasPin { get { lock (gate) return state.PinHash != null; } }
    public bool IsLocked { get { lock (gate) return state.Locked; } }
    public int FailureCount { get { lock (gate) return state.FailureCount; } }
    public DateTimeOffset? LockedAt { get { lock (gate) return state.LockedAt; } }

    public static bool IsSixDigitPin(string? pin) =>
        pin != null && pin.Length == 6 && pin.All(c => c is >= '0' and <= '9');

    public bool SetPin(string pin)
    {
        if (!IsSixDigitPin(pin)) return false;
        byte[] salt = RandomNumberGenerator.GetBytes(SaltBytes);
        byte[] hash = Rfc2898DeriveBytes.Pbkdf2(Encoding.ASCII.GetBytes(pin), salt, Pbkdf2Iterations, HashAlgorithmName.SHA256, HashBytes);
        string encoded = $"pbkdf2-sha256${Pbkdf2Iterations}${Convert.ToBase64String(salt)}${Convert.ToBase64String(hash)}";
        lock (gate)
        {
            var next = state with { PinHash = encoded };
            SaveLocked(next);
            state = next;
        }
        return true;
    }

    public bool VerifyPin(string pin)
    {
        string? stored;
        lock (gate) stored = state.PinHash;
        return VerifyPinHash(stored, pin);
    }

    // ロック判定 → PIN検証 → 失敗カウント加算 → 5回到達時のロック＆永続化を排他制御下で一貫して行う。
    // 失敗回数を数えるのは登録済み端末の認証成功後に限る（呼び出し側で保証する）。
    // 認証成功時に累計失敗回数はリセットしない（設計どおり）。
    public PinVerifyResult TryVerifyPin(string pin)
    {
        lock (gate)
        {
            if (state.Locked)
                return new PinVerifyResult(PinVerifyStatus.Locked, state.FailureCount, false);
            if (state.PinHash == null)
                return new PinVerifyResult(PinVerifyStatus.NoPin, state.FailureCount, false);
            if (VerifyPinHash(state.PinHash, pin))
                return new PinVerifyResult(PinVerifyStatus.Succeeded, state.FailureCount, false);

            int newCount = state.FailureCount + 1;
            bool justLocked = newCount >= MaxPinFailures;
            state = justLocked
                ? state with { FailureCount = newCount, Locked = true, LockedAt = DateTimeOffset.Now }
                : state with { FailureCount = newCount };
            SaveLocked(state);
            return new PinVerifyResult(justLocked ? PinVerifyStatus.Locked : PinVerifyStatus.InvalidPin, state.FailureCount, justLocked);
        }
    }

    private static bool VerifyPinHash(string? stored, string pin)
    {
        if (stored == null || !IsSixDigitPin(pin)) return false;
        string[] parts = stored.Split('$');
        if (parts.Length != 4 || parts[0] != "pbkdf2-sha256" ||
            !int.TryParse(parts[1], out int iterations) || iterations < 1 || iterations > MaxPbkdf2Iterations) return false;
        byte[] salt, expected;
        try
        {
            salt = Convert.FromBase64String(parts[2]);
            expected = Convert.FromBase64String(parts[3]);
        }
        catch (FormatException) { return false; }
        if (salt.Length != SaltBytes || expected.Length != HashBytes) return false;
        byte[] actual = Rfc2898DeriveBytes.Pbkdf2(Encoding.ASCII.GetBytes(pin), salt, iterations, HashAlgorithmName.SHA256, HashBytes);
        return CryptographicOperations.FixedTimeEquals(expected, actual);
    }

    // 失敗回数を数えるのは登録済み端末の認証成功後に限る（呼び出し側で保証する）。
    // 未登録端末の要求で数えると、第三者が正規端末をロックできてしまう。
    public int RecordFailure()
    {
        lock (gate)
        {
            int newCount = state.FailureCount + 1;
            bool shouldLock = state.Locked || newCount >= MaxPinFailures;
            DateTimeOffset? lockedAt = shouldLock ? (state.LockedAt ?? DateTimeOffset.Now) : null;
            state = state with { FailureCount = newCount, Locked = shouldLock, LockedAt = lockedAt };
            SaveLocked(state);
            return state.FailureCount;
        }
    }

    public void Lock()
    {
        lock (gate)
        {
            state = state with { Locked = true, LockedAt = state.LockedAt ?? DateTimeOffset.Now };
            SaveLocked(state);
        }
    }

    public void Unlock()
    {
        lock (gate)
        {
            var next = state with { Locked = false, LockedAt = null, FailureCount = 0 };
            SaveLocked(next);
            state = next;
        }
    }

    private State Load()
    {
        try
        {
            if (File.Exists(path))
            {
                var loaded = JsonSerializer.Deserialize<State>(File.ReadAllText(path));
                if (loaded != null) return loaded;
            }
        }
        catch (Exception ex) when (ex is IOException or UnauthorizedAccessException or JsonException) { }
        return new State(null, 0, false, null);
    }

    private void SaveLocked(State target)
    {
        HostStorage.WriteJsonAtomic(path, target, adminOnlyAcl: adminOnlyAcl);
    }
}
