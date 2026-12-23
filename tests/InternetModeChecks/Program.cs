using System.IO.Pipelines;
using System.Net;
using System.Net.NetworkInformation;
using System.Net.Sockets;
using System.Security.Cryptography;
using System.Text;
using PocketFit.Hosting;

int failures = 0;

async Task RunCheckAsync(string name, Func<Task> check)
{
    try
    {
        await check();
        Console.WriteLine($"PASS: {name}");
    }
    catch (Exception ex)
    {
        failures++;
        Console.WriteLine($"FAIL: {name}: {ex.Message}");
        Console.WriteLine(ex.StackTrace);
    }
}

void Assert(bool condition, string message)
{
    if (!condition) throw new Exception(message);
}

static string CreateTempDir()
{
    string dir = Path.Combine(Path.GetTempPath(), "PocketFitInternetModeTests", Guid.NewGuid().ToString("N"));
    Directory.CreateDirectory(dir);
    return dir;
}

static (ECDsa Key, string PublicKeyB64, string KeyId) CreateDeviceKey()
{
    var key = ECDsa.Create(ECCurve.NamedCurves.nistP256);
    byte[] spki = key.ExportSubjectPublicKeyInfo();
    string b64 = Convert.ToBase64String(spki);
    string keyId = Convert.ToHexString(SHA256.HashData(spki));
    return (key, b64, keyId);
}

static StreamHello MakeRegisteredHello(string publicKeyB64, string name = "TestPhone") =>
    new(name, LoginMethod.Registered, "-", publicKeyB64, 1080, 60, 20);

static (Stream Server, Stream Client) CreateDuplexStreams()
{
    var s2c = new Pipe();
    var c2s = new Pipe();
    return (new DuplexPipeStream(c2s.Reader, s2c.Writer), new DuplexPipeStream(s2c.Reader, c2s.Writer));
}

static async Task AnswerChallengeAsync(Stream client, ECDsa key, CancellationToken ct)
{
    var (kind, challenge) = await Wire.Read(client, 512, ct);
    if (kind != Wire.Challenge || challenge.Length != 32)
        throw new Exception($"Expected Challenge (32 bytes), got kind={kind}, len={challenge.Length}");
    byte[] sig = key.SignData(challenge, HashAlgorithmName.SHA256, DSASignatureFormat.Rfc3279DerSequence);
    await Wire.Write(client, Wire.Proof, sig, ct);
}

static HostRuntime CreateRuntime(string dir, TrustedDevices devices, RemoteAccessStore remoteAccess, List<string> logs)
{
    var opts = new HostOptions(
        Address: IPAddress.Loopback,
        Ffmpeg: "",
        Encoder: "h264",
        Bluetooth: false,
        DataDirectory: dir,
        EnableUsbAdb: false,
        RemoteAccess: remoteAccess);
    return new HostRuntime(opts, msg => { lock (logs) logs.Add(msg); }, trustedDevices: devices);
}

// 受け入れテスト1: 並行接続でロック判定通過後に異なるPINを一斉送信しても累計5回まで、ロック後の認証成功・配信開始が起きない。
await RunCheckAsync("1a. Concurrent wrong PINs stop strictly at 5 failures and lock", async () =>
{
    string dir = CreateTempDir();
    try
    {
        var devices = new TrustedDevices(dir);
        var remoteAccess = new RemoteAccessStore(dir);
        var logs = new List<string>();
        var runtime = CreateRuntime(dir, devices, remoteAccess, logs);
        Assert(runtime.SetRemotePin("123456"), "SetRemotePin failed");

        var (key, pubB64, keyId) = CreateDeviceKey();
        using var _ = key;
        devices.Register(keyId, "PhoneA");
        Assert(devices.SetRemoteAllowed(keyId, true), "SetRemoteAllowed failed");

        const int concurrency = 8;
        var allReady = new CountdownEvent(concurrency);
        var release = new TaskCompletionSource(TaskCreationOptions.RunContinuationsAsynchronously);
        using var cts = new CancellationTokenSource(TimeSpan.FromSeconds(30));

        var tasks = new List<Task<bool>>();
        for (int i = 0; i < concurrency; i++)
        {
            int idx = i;
            tasks.Add(Task.Run(async () =>
            {
                var (serverStream, clientStream) = CreateDuplexStreams();
                using var socket = new TcpClient();
                var hello = MakeRegisteredHello(pubB64, $"Phone-{idx}");
                var peer = IPAddress.Parse($"100.64.0.{10 + idx}");

                var serverTask = runtime.Authorize(serverStream, socket, peer, hello, $"Phone-{idx}", ListenerKind.Tailscale, cts.Token);
                await AnswerChallengeAsync(clientStream, key, cts.Token);
                var (kind, _) = await Wire.Read(clientStream, 512, cts.Token);
                Assert(kind == Wire.PinRequired, $"Conn {idx}: expected PinRequired, got {kind}");

                allReady.Signal();
                await release.Task;

                // 全接続がロック判定通過後に一斉に誤PINを送信
                string wrongPin = $"{900000 + idx:D6}";
                await Wire.Write(clientStream, Wire.PinResponse, Encoding.UTF8.GetBytes(wrongPin), cts.Token);
                var (respKind, _) = await Wire.Read(clientStream, 512, cts.Token);
                Assert(respKind == Wire.Error, $"Conn {idx}: expected Error, got {respKind}");
                return await serverTask;
            }, cts.Token));
        }

        Assert(allReady.Wait(TimeSpan.FromSeconds(10)), "Timed out waiting for concurrent handshakes");
        release.TrySetResult();
        bool[] results = await Task.WhenAll(tasks);

        Assert(results.All(r => !r), "No concurrent wrong-PIN connection should succeed");
        Assert(remoteAccess.IsLocked, "RemoteAccessStore must be locked");
        Assert(remoteAccess.FailureCount == RemoteAccessStore.MaxPinFailures,
            $"Expected exactly {RemoteAccessStore.MaxPinFailures} failures, got {remoteAccess.FailureCount}");
    }
    finally { Directory.Delete(dir, true); }
});

await RunCheckAsync("1b. Concurrent wave with valid PIN after lock cannot activate session; success does not reset failure count", async () =>
{
    string dir = CreateTempDir();
    try
    {
        var devices = new TrustedDevices(dir);
        var remoteAccess = new RemoteAccessStore(dir);
        var logs = new List<string>();
        var runtime = CreateRuntime(dir, devices, remoteAccess, logs);
        Assert(runtime.SetRemotePin("246810"), "SetRemotePin failed");

        var (key, pubB64, keyId) = CreateDeviceKey();
        using var _ = key;
        devices.Register(keyId, "PhoneB");
        Assert(devices.SetRemoteAllowed(keyId, true), "SetRemoteAllowed failed");

        // 2回失敗 → 正しいPINで成功しても累計失敗回数は2のまま（現行仕様維持）
        Assert(remoteAccess.TryVerifyPin("000001").Status == PinVerifyStatus.InvalidPin, "fail 1");
        Assert(remoteAccess.TryVerifyPin("000002").Status == PinVerifyStatus.InvalidPin, "fail 2");
        Assert(remoteAccess.TryVerifyPin("246810").Status == PinVerifyStatus.Succeeded, "valid pin should succeed");
        Assert(remoteAccess.FailureCount == 2, $"Expected failure count to remain 2, got {remoteAccess.FailureCount}");

        // さらに2回失敗させて累計4回にする
        Assert(remoteAccess.TryVerifyPin("000003").Status == PinVerifyStatus.InvalidPin, "fail 3");
        Assert(remoteAccess.TryVerifyPin("000004").Status == PinVerifyStatus.InvalidPin, "fail 4");
        Assert(!remoteAccess.IsLocked && remoteAccess.FailureCount == 4, "Expected 4 failures unlocked");

        // 2本同時接続し、1本目が5回目失敗→ロック確定した後に2本目が正しいPINを送っても拒否されること
        using var cts = new CancellationTokenSource(TimeSpan.FromSeconds(15));
        var (s1, c1) = CreateDuplexStreams();
        var (s2, c2) = CreateDuplexStreams();
        using var sock1 = new TcpClient();
        using var sock2 = new TcpClient();
        var hello = MakeRegisteredHello(pubB64, "PhoneB");

        var t1 = runtime.Authorize(s1, sock1, IPAddress.Parse("100.64.0.21"), hello, "PhoneB-1", ListenerKind.Tailscale, cts.Token);
        var t2 = runtime.Authorize(s2, sock2, IPAddress.Parse("100.64.0.22"), hello, "PhoneB-2", ListenerKind.Tailscale, cts.Token);

        await AnswerChallengeAsync(c1, key, cts.Token);
        await AnswerChallengeAsync(c2, key, cts.Token);
        Assert((await Wire.Read(c1, 512, cts.Token)).Kind == Wire.PinRequired, "c1 PinRequired");
        Assert((await Wire.Read(c2, 512, cts.Token)).Kind == Wire.PinRequired, "c2 PinRequired");

        // 1本目が誤PIN → 5回目到達でロック
        await Wire.Write(c1, Wire.PinResponse, Encoding.UTF8.GetBytes("999999"), cts.Token);
        Assert((await Wire.Read(c1, 512, cts.Token)).Kind == Wire.Error, "c1 Error");
        Assert(!await t1, "t1 must fail");
        Assert(remoteAccess.IsLocked && remoteAccess.FailureCount == 5, "Must be locked at 5");

        // 2本目は既にロック判定を通過してPIN待ちだったが、正PINを送っても拒否される
        await Wire.Write(c2, Wire.PinResponse, Encoding.UTF8.GetBytes("246810"), cts.Token);
        Assert((await Wire.Read(c2, 512, cts.Token)).Kind == Wire.Error, "c2 Error after lock");
        Assert(!await t2, "t2 must fail after lock");
    }
    finally { Directory.Delete(dir, true); }
});

// 受け入れテスト2: PIN入力待ち中に別接続でロック / 遠隔許可取り消しが起きた場合、待ち状態の接続がセッション有効化に進めない。
await RunCheckAsync("2. Revoking remote permission while waiting for PIN blocks session activation", async () =>
{
    string dir = CreateTempDir();
    try
    {
        var devices = new TrustedDevices(dir);
        var remoteAccess = new RemoteAccessStore(dir);
        var logs = new List<string>();
        var runtime = CreateRuntime(dir, devices, remoteAccess, logs);
        Assert(runtime.SetRemotePin("135790"), "SetRemotePin failed");

        var (key, pubB64, keyId) = CreateDeviceKey();
        using var _ = key;
        devices.Register(keyId, "PhoneC");
        Assert(devices.SetRemoteAllowed(keyId, true), "SetRemoteAllowed failed");

        using var cts = new CancellationTokenSource(TimeSpan.FromSeconds(15));
        var (serverStream, clientStream) = CreateDuplexStreams();
        using var sock = new TcpClient();
        var hello = MakeRegisteredHello(pubB64, "PhoneC");

        var authTask = runtime.Authorize(serverStream, sock, IPAddress.Parse("100.64.0.30"), hello, "PhoneC", ListenerKind.Tailscale, cts.Token);
        await AnswerChallengeAsync(clientStream, key, cts.Token);
        Assert((await Wire.Read(clientStream, 512, cts.Token)).Kind == Wire.PinRequired, "Expected PinRequired");

        // PIN入力待ちの間に遠隔許可を取り消す
        Assert(runtime.SetRemoteAllowed(keyId, false), "Revoke failed");

        // 正しいPINを送っても拒否され、セッション有効化に進めない
        await Wire.Write(clientStream, Wire.PinResponse, Encoding.UTF8.GetBytes("135790"), cts.Token);
        var (respKind, _) = await Wire.Read(clientStream, 512, cts.Token);
        Assert(respKind == Wire.Error, $"Expected Error after revoke, got {respKind}");
        Assert(!await authTask, "Authorize must return false after revoke");
    }
    finally { Directory.Delete(dir, true); }
});

// 受け入れテスト3: PIN変更・ロック発生・ロック解除・遠隔許可取り消し→再許可・登録解除の直後に旧トークンが使えない。
await RunCheckAsync("3. Session tokens are invalidated on PIN change, lock/unlock, revoke+reallow, and forget", async () =>
{
    string dir = CreateTempDir();
    try
    {
        var devices = new TrustedDevices(dir);
        var remoteAccess = new RemoteAccessStore(dir);
        var logs = new List<string>();
        var runtime = CreateRuntime(dir, devices, remoteAccess, logs);
        Assert(runtime.SetRemotePin("112233"), "SetRemotePin failed");

        var (key, pubB64, keyId) = CreateDeviceKey();
        using var _ = key;
        devices.Register(keyId, "PhoneD");
        Assert(devices.SetRemoteAllowed(keyId, true), "SetRemoteAllowed failed");

        async Task<byte[]> AcquireTokenAsync(string pin)
        {
            using var cts = new CancellationTokenSource(TimeSpan.FromSeconds(10));
            var (s, c) = CreateDuplexStreams();
            var task = runtime.AuthenticateRemotePinAsync(s, keyId, "PhoneD", IPAddress.Parse("100.64.0.40"), cts.Token);
            Assert((await Wire.Read(c, 512, cts.Token)).Kind == Wire.PinRequired, "PinRequired");
            await Wire.Write(c, Wire.PinResponse, Encoding.UTF8.GetBytes(pin), cts.Token);
            var (okKind, tokenBytes) = await Wire.Read(c, 512, cts.Token);
            Assert(okKind == Wire.PinOk && tokenBytes.Length > 0, "Expected PinOk with token");
            Assert(await task, "AuthenticateRemotePinAsync should succeed");
            return tokenBytes;
        }

        // 3a. PIN変更で旧トークン無効化
        byte[] tok1 = await AcquireTokenAsync("112233");
        Assert(runtime.ValidateSessionToken(keyId, tok1), "tok1 should initially be valid");
        Assert(runtime.SetRemotePin("445566"), "Change PIN failed");
        Assert(!runtime.ValidateSessionToken(keyId, tok1), "tok1 must be invalid after PIN change");

        // 3b. ロック発生＆ロック解除で旧トークン無効化
        byte[] tok2 = await AcquireTokenAsync("445566");
        Assert(runtime.ValidateSessionToken(keyId, tok2), "tok2 should initially be valid");
        for (int i = 0; i < RemoteAccessStore.MaxPinFailures; i++)
        {
            using var cts = new CancellationTokenSource(TimeSpan.FromSeconds(10));
            var (s, c) = CreateDuplexStreams();
            var t = runtime.AuthenticateRemotePinAsync(s, keyId, "PhoneD", IPAddress.Parse("100.64.0.40"), cts.Token);
            Assert((await Wire.Read(c, 512, cts.Token)).Kind == Wire.PinRequired, "PinRequired");
            await Wire.Write(c, Wire.PinResponse, Encoding.UTF8.GetBytes("000000"), cts.Token);
            Assert((await Wire.Read(c, 512, cts.Token)).Kind == Wire.Error, "Error");
            Assert(!await t, "Wrong PIN should fail");
        }
        Assert(remoteAccess.IsLocked, "Should be locked after 5 failures");
        Assert(!runtime.ValidateSessionToken(keyId, tok2), "tok2 must be invalid while locked");
        runtime.UnlockRemote();
        Assert(!runtime.ValidateSessionToken(keyId, tok2), "tok2 must remain invalid after unlock");

        // 3c. 遠隔許可取り消し → 再許可後も旧トークン無効
        byte[] tok3 = await AcquireTokenAsync("445566");
        Assert(runtime.ValidateSessionToken(keyId, tok3), "tok3 should initially be valid");
        Assert(runtime.SetRemoteAllowed(keyId, false), "Revoke failed");
        Assert(!runtime.ValidateSessionToken(keyId, tok3), "tok3 invalid after revoke");
        Assert(runtime.SetRemoteAllowed(keyId, true), "Re-allow failed");
        Assert(!runtime.ValidateSessionToken(keyId, tok3), "tok3 must remain invalid after re-allow");

        // 3d. 登録解除で旧トークン無効
        byte[] tok4 = await AcquireTokenAsync("445566");
        Assert(runtime.ValidateSessionToken(keyId, tok4), "tok4 should initially be valid");
        Assert(runtime.ForgetDevice(keyId), "ForgetDevice failed");
        Assert(!runtime.ValidateSessionToken(keyId, tok4), "tok4 must be invalid after ForgetDevice");
    }
    finally { Directory.Delete(dir, true); }
});

// 受け入れテスト4: Tailscale停止・未導入で 100.64.0.0/10 の非Tailscale NICがある環境では返さない（フェイルクローズ）。
await RunCheckAsync("4. Tailscale NIC selection does not fall back to non-Tailscale CGNAT NICs", () =>
{
    var nonTailscaleOnly = new (string, string, OperationalStatus, IEnumerable<IPAddress>)[]
    {
        ("Ethernet", "Intel(R) Ethernet Connection", OperationalStatus.Up, [IPAddress.Parse("100.64.10.20")]),
        ("Tailscale", "Tailscale Tunnel", OperationalStatus.Down, [IPAddress.Parse("100.100.1.2")])
    };
    var result1 = HostNetwork.SelectTailscaleAddresses(nonTailscaleOnly);
    Assert(result1.Count == 0, $"Expected 0 Tailscale addresses when Tailscale NIC is down, got {result1.Count}");

    var withActiveTailscale = new (string, string, OperationalStatus, IEnumerable<IPAddress>)[]
    {
        ("Ethernet", "Carrier CGNAT Adapter", OperationalStatus.Up, [IPAddress.Parse("100.64.10.20")]),
        ("wg0", "Tailscale Tunnel", OperationalStatus.Up, [IPAddress.Parse("100.100.2.3"), IPAddress.Parse("192.168.1.50")])
    };
    var result2 = HostNetwork.SelectTailscaleAddresses(withActiveTailscale);
    Assert(result2.Count == 1 && result2[0].Equals(IPAddress.Parse("100.100.2.3")),
        $"Expected only 100.100.2.3, got [{string.Join(", ", result2)}]");
    return Task.CompletedTask;
});

// 受け入れテスト5: 5回到達とロックの原子的永続化、再起動後維持、保存失敗エラー伝播、破損データ耐性。
await RunCheckAsync("5. Lock persistence atomicity, reload, save error propagation, and corrupt hash resilience", () =>
{
    string dir = CreateTempDir();
    try
    {
        var store = new RemoteAccessStore(dir);
        Assert(store.SetPin("654321"), "SetPin failed");
        for (int i = 1; i <= 4; i++)
        {
            int c = store.RecordFailure();
            Assert(c == i && !store.IsLocked, $"Failure {i} should not lock yet");
        }
        int fifth = store.RecordFailure();
        Assert(fifth == 5 && store.IsLocked && store.LockedAt != null, "5th RecordFailure must atomically lock");

        // 再起動相当：別インスタンスで再読み込みしてもロックが維持される
        var reloaded = new RemoteAccessStore(dir);
        Assert(reloaded.IsLocked && reloaded.FailureCount == 5 && reloaded.LockedAt != null,
            "Reloaded store must preserve lock state");

        // 破損ハッシュ耐性（空ハッシュ・ソルト長不正・異常イテレーション）
        string jsonPath = Path.Combine(dir, "remote-access.json");
        File.WriteAllText(jsonPath, """{"PinHash":"pbkdf2-sha256$600000$AAAA$","FailureCount":0,"Locked":false,"LockedAt":null}""");
        var corruptStore = new RemoteAccessStore(dir);
        Assert(!corruptStore.VerifyPin("654321"), "Corrupt hash must return false without throwing");
        Assert(corruptStore.TryVerifyPin("654321").Status == PinVerifyStatus.InvalidPin, "Corrupt hash must fail cleanly");

        // 保存失敗がエラーとして表面化する（remote-access.json を同名ディレクトリにして WriteJsonAtomic を確実に失敗させる）
        string blockedDir = CreateTempDir();
        try
        {
            var blockedStore = new RemoteAccessStore(blockedDir);
            Directory.CreateDirectory(Path.Combine(blockedDir, "remote-access.json"));

            bool setPinThrew = false;
            try { blockedStore.SetPin("123456"); }
            catch (Exception ex) when (ex is IOException or UnauthorizedAccessException) { setPinThrew = true; }
            Assert(setPinThrew, "SetPin must propagate save failure");
            Assert(!blockedStore.HasPin, "SetPin failure must not corrupt in-memory PinHash");

            bool recordThrew = false;
            try { blockedStore.RecordFailure(); }
            catch (Exception ex) when (ex is IOException or UnauthorizedAccessException) { recordThrew = true; }
            Assert(recordThrew, "RecordFailure must propagate save failure");

            bool unlockThrew = false;
            try { blockedStore.Unlock(); }
            catch (Exception ex) when (ex is IOException or UnauthorizedAccessException) { unlockThrew = true; }
            Assert(unlockThrew, "Unlock must propagate save failure");
        }
        finally { Directory.Delete(blockedDir, true); }
    }
    finally { Directory.Delete(dir, true); }
    return Task.CompletedTask;
});

// 受け入れテスト6: LAN接続はロック中も含め従来どおり利用できる。
await RunCheckAsync("6. LAN connections continue to work even while remote access is locked", async () =>
{
    string dir = CreateTempDir();
    try
    {
        var devices = new TrustedDevices(dir);
        var remoteAccess = new RemoteAccessStore(dir);
        var logs = new List<string>();
        var runtime = CreateRuntime(dir, devices, remoteAccess, logs);
        Assert(runtime.SetRemotePin("778899"), "SetRemotePin failed");
        for (int i = 0; i < RemoteAccessStore.MaxPinFailures; i++) remoteAccess.RecordFailure();
        Assert(remoteAccess.IsLocked, "Remote access should be locked");

        var (key, pubB64, keyId) = CreateDeviceKey();
        using var _ = key;
        devices.Register(keyId, "LanPhone");
        // RemoteAllowed は false のまま、かつ remoteAccess.IsLocked == true

        using var cts = new CancellationTokenSource(TimeSpan.FromSeconds(10));
        var (serverStream, clientStream) = CreateDuplexStreams();
        using var sock = new TcpClient();
        var hello = MakeRegisteredHello(pubB64, "LanPhone");

        var authTask = runtime.Authorize(serverStream, sock, IPAddress.Parse("192.168.1.50"), hello, "LanPhone", ListenerKind.Lan, cts.Token);
        await AnswerChallengeAsync(clientStream, key, cts.Token);
        Assert(await authTask, "LAN Authorize must succeed even when remote access is locked");
        runtime.Disconnect();
    }
    finally { Directory.Delete(dir, true); }
});

// 受け入れテスト7: 0.0.0.0 単一リスナーでの着信先アドレスによる LAN/Tailscale 動的分類とフェイルクローズ。
await RunCheckAsync("7. Dynamic connection classification routes Tailscale/LAN safely and fails closed", () =>
{
    var tsLocal = IPAddress.Parse("100.78.209.106");
    var tsPeer = IPAddress.Parse("100.100.20.30");
    var lanLocal = IPAddress.Parse("192.168.0.42");
    var lanPeer = IPAddress.Parse("192.168.0.100");
    var cgnatOther = IPAddress.Parse("100.64.10.20");
    var publicPeer = IPAddress.Parse("8.8.8.8");

    // Tailscale 未稼働時: 非Tailscale CGNAT や Tailscale IP からの着信は拒否（フェイルクローズ）
    IPAddress[] noTailscale = [];
    Assert(HostRuntime.ClassifyAcceptedConnection(tsLocal, tsPeer, noTailscale) == null,
        "Must reject Tailscale peer when Tailscale NIC is not active");
    Assert(HostRuntime.ClassifyAcceptedConnection(cgnatOther, tsPeer, noTailscale) == null,
        "Must reject CGNAT peer on non-Tailscale NIC");
    Assert(HostRuntime.ClassifyAcceptedConnection(lanLocal, lanPeer, noTailscale) == ListenerKind.Lan,
        "LAN peer on LAN NIC must classify as Lan");
    Assert(HostRuntime.ClassifyAcceptedConnection(IPAddress.Loopback, IPAddress.Loopback, noTailscale) == ListenerKind.Lan,
        "Loopback USB-C peer must classify as Lan");

    // Tailscale が後から稼働した場合: Tailscale NIC 宛ての Tailscale ピアは Tailscale 経路へ分類
    IPAddress[] withTailscale = [tsLocal];
    Assert(HostRuntime.ClassifyAcceptedConnection(tsLocal, tsPeer, withTailscale) == ListenerKind.Tailscale,
        "Tailscale peer on active Tailscale NIC must classify as Tailscale");
    Assert(HostRuntime.ClassifyAcceptedConnection(tsLocal, lanPeer, withTailscale) == null,
        "LAN peer arriving on Tailscale NIC must be rejected");
    Assert(HostRuntime.ClassifyAcceptedConnection(lanLocal, tsPeer, withTailscale) == null,
        "Tailscale peer arriving on LAN NIC must be rejected");
    Assert(HostRuntime.ClassifyAcceptedConnection(cgnatOther, tsPeer, withTailscale) == null,
        "Tailscale peer arriving on non-Tailscale CGNAT NIC must be rejected");
    Assert(HostRuntime.ClassifyAcceptedConnection(lanLocal, publicPeer, withTailscale) == null,
        "Public IP must be rejected on LAN NIC");
    Assert(HostRuntime.ClassifyAcceptedConnection(tsLocal, publicPeer, withTailscale) == null,
        "Public IP must be rejected on Tailscale NIC");
    Assert(HostRuntime.ClassifyAcceptedConnection(lanLocal, lanPeer, withTailscale) == ListenerKind.Lan,
        "LAN peer on LAN NIC must still classify as Lan when Tailscale is active");

    return Task.CompletedTask;
});

Console.WriteLine(failures == 0 ? "ALL CHECKS PASSED" : $"{failures} CHECK(S) FAILED");
return failures == 0 ? 0 : 1;

sealed class DuplexPipeStream(PipeReader reader, PipeWriter writer) : Stream
{
    private readonly Stream readStream = reader.AsStream();
    private readonly Stream writeStream = writer.AsStream();

    public override bool CanRead => true;
    public override bool CanSeek => false;
    public override bool CanWrite => true;
    public override long Length => throw new NotSupportedException();
    public override long Position { get => throw new NotSupportedException(); set => throw new NotSupportedException(); }
    public override void Flush() => writeStream.Flush();
    public override Task FlushAsync(CancellationToken ct) => writeStream.FlushAsync(ct);
    public override int Read(byte[] buffer, int offset, int count) => readStream.Read(buffer, offset, count);
    public override ValueTask<int> ReadAsync(Memory<byte> buffer, CancellationToken ct = default) => readStream.ReadAsync(buffer, ct);
    public override void Write(byte[] buffer, int offset, int count) => writeStream.Write(buffer, offset, count);
    public override ValueTask WriteAsync(ReadOnlyMemory<byte> buffer, CancellationToken ct = default) => writeStream.WriteAsync(buffer, ct);
    public override long Seek(long offset, SeekOrigin origin) => throw new NotSupportedException();
    public override void SetLength(long value) => throw new NotSupportedException();
}
