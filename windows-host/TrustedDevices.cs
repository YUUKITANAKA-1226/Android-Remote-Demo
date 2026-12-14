using System.Security.Cryptography;
using System.Text;
using System.Text.Json;

namespace PocketFit.Hosting;

public sealed record TrustedDevice(string KeyId, string Name, DateTimeOffset RegisteredAt, bool RemoteAllowed = false);

public sealed class TrustedDevices(string directory)
{
    private readonly string mutexName = GetMutexName(directory);

    public TrustedDevices() : this(HostNetwork.DataDirectory) { }

    public IReadOnlyList<TrustedDevice> List() => Access(devices => devices.OrderByDescending(device => device.RegisteredAt).ToArray());

    internal bool Contains(string keyId) => Access(devices => devices.Any(device => device.KeyId == keyId));

    internal TrustedDevice? Get(string keyId) => Access(devices => devices.FirstOrDefault(device => device.KeyId == keyId));

    // インターネットモード（設計書 3.2）：端末単位の遠隔接続許可。既定は不許可。
    // 既存の登録情報（RemoteAllowed なし）も未設定＝不許可として読み込む。
    // トレイ（別アセンブリ）から呼ぶため public にする。
    public bool SetRemoteAllowed(string keyId, bool allowed) => Access(devices =>
    {
        int index = devices.FindIndex(device => device.KeyId == keyId);
        if (index < 0) return false;
        if (devices[index].RemoteAllowed == allowed) return true;
        devices[index] = devices[index] with { RemoteAllowed = allowed };
        Save(devices);
        return true;
    });

    internal void Register(string keyId, string name) => Access(devices =>
    {
        devices.RemoveAll(device => device.KeyId == keyId);
        devices.Add(new TrustedDevice(keyId, name, DateTimeOffset.Now));
        Save(devices);
        return true;
    });

    public bool Forget(string keyId) => Access(devices =>
    {
        if (devices.RemoveAll(device => device.KeyId == keyId) == 0) return false;
        Save(devices);
        return true;
    });

    private string PathName => Path.Combine(directory, "trusted-devices.json");

    private T Access<T>(Func<List<TrustedDevice>, T> action)
    {
        using var mutex = new Mutex(false, mutexName);
        try
        {
            if (!mutex.WaitOne(TimeSpan.FromSeconds(2))) throw new IOException("端末の登録情報を編集中です。");
        }
        catch (AbandonedMutexException) { }

        try
        {
            List<TrustedDevice> devices = [];
            try
            {
                if (File.Exists(PathName))
                    devices = JsonSerializer.Deserialize<List<TrustedDevice>>(File.ReadAllText(PathName))
                        ?? throw new IOException("端末の登録情報を読み込めませんでした。");
            }
            catch (JsonException error) { throw new IOException("端末の登録情報を読み込めませんでした。", error); }
            return action(devices);
        }
        finally { mutex.ReleaseMutex(); }
    }

    private void Save(List<TrustedDevice> devices) => HostStorage.WriteJsonAtomic(PathName, devices);

    private static string GetMutexName(string directory)
    {
        string normalized = Path.GetFullPath(directory).TrimEnd(Path.DirectorySeparatorChar, Path.AltDirectorySeparatorChar).ToUpperInvariant();
        string hash = Convert.ToHexString(SHA256.HashData(Encoding.UTF8.GetBytes(normalized)))[..16];
        return $@"Global\PocketFitRemote.TrustedDevices.{hash}";
    }
}
