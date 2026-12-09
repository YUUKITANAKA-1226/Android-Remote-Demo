# 映像・音声（Windows 送信側）アーキテクチャ

Windows ホストが、画面と音声を取り込み、エンコードして Android へ送るまでの構成です。判断の背景は [DESIGN.md](DESIGN.md)、通信の仕様は [protocol](../../protocol/ARCHITECTURE.md)、受信側は [video/android](../android/ARCHITECTURE.md) を参照してください。

## 1. プロセス構成（単一実行ファイル・モード分離）

配布物 `PocketFitRemote.exe` は単一のバイナリで、起動引数によって役割を分けます。入力側のプロセス（VIIPER など）も、同じ構成の中で動きます。

```mermaid
flowchart LR
  subgraph S0[Session 0 / LocalSystem]
    SVC["PocketFitRemote.exe --service\nWindows サービス (監視)"]
  end
  subgraph S1[Active Console Session / LocalSystem]
    WRK["PocketFitRemote.exe --worker\n配信・入力ワーカー"]
    FF["ffmpeg.exe\nwinsta0\\Default / Winlogon"]
    VP["viiper.exe\n仮想 USB HID (127.0.0.1限定)"]
    WRK --> FF
    WRK --> VP
  end
  subgraph U1[Active User Session / 一般ユーザー]
    TRAY["PocketFitRemote.exe\nトレイ UI"]
    ADB["UsbAdbBridge\nadb reverse tcp:47990"]
    TRAY --> ADB
  end
  SVC -->|トークン複製 + SessionId 指定起動| WRK
  TRAY <-->|Named Pipe\nローカル専用 IPC| WRK
```

**背景**: 一般ユーザー権限のトレイアプリだけでは、Windows が UAC 確認画面やロック画面（セキュアデスクトップ `WinSta0\Winlogon`）に切り替わった時点で、配信を続けられません。映像キャプチャ（`ddagrab` / `gdigrab`）が `Default` デスクトップに固定され、`SendInput` も UIPI で届かないためです。`LocalSystem` のサービスとセッションワーカーに分けることで、Windows のセキュリティ設定を弱めずに、Pocket Fit だけで UAC の承認やロック画面の解除まで行えます。

### 各コンポーネントの役割

1. **Windows サービス（`PocketFitRemoteService` / `--service`）**
   - Session 0 で `LocalSystem` として常駐し、`WTSGetActiveConsoleSessionId()` と `SERVICE_CONTROL_SESSIONCHANGE` を監視します。
   - アクティブなコンソールセッションへ、`LocalSystem` トークン（`TokenSessionId` を切り替え）で `--worker` を起動・維持します（ログオン前のロック画面でも稼働します）。
   - 停止・シャットダウン時は、名前付きイベントでワーカーへ終了を通知し、PC スピーカーの既定出力の復元などを行ってから終了します。
   - 起動時に、`%ProgramData%\PocketFitRemote` の ACL と、プライベート LAN 限定のファイアウォール規則を冪等に適用します。
2. **セッションワーカー（`--worker`）**
   - アクティブセッション内で `LocalSystem` 権限として動作し、DXGI / WASAPI / `Default`・`Winlogon` デスクトップへアクセスします。
   - `HostRuntime` を実行し、ローカル名前付きパイプ `\\.\pipe\PocketFitRemote.Service` でトレイ UI からの制御を受け付けます。
   - 映像キャプチャは、`Default` ↔ `Winlogon` の切替を検知すると、接続を切らずに `CreateProcessW (lpDesktop)` で FFmpeg を自動で再起動します（`ddagrab` が `Winlogon` で出力しなければ `gdigrab` へフォールバック）。
3. **トレイ UI（一般ユーザーセッション）**
   - サービス稼働中は、名前付きパイプ経由で、状態表示・待ち受けの開始/停止・承認/拒否・端末管理・設定変更を行います。
   - USB-C 接続用の `UsbAdbBridge` は、ユーザーセッションで ADB を実行します。対象端末へ `adb reverse tcp:47990 tcp:47990` を設定し、以降は `reverse --list` で確認して、消えたら再設定します。トンネルを確立できた端末を **USB-C 準備完了** の台数に含めます。サービス側がユーザー領域の `adb.exe` を直接実行することはありません。
   - `MobileHotspot` は、配信待ち受けと自動起動の設定に合わせて、Windows のモバイルホットスポットを制御します。自動起動が有効な間は、約 15 秒間隔で再確認し、Windows の省電力などで停止した場合は起動を試みます。設定は待ち受け中にも適用され、アプリが起動したホットスポットを停止の対象とします。
4. **サービス未導入時（ユーザーモード）**
   - 従来どおり一般ユーザー権限で動作します。ロック画面や UAC で切断せず、`Default` に戻るまで待機して、映像キャプチャを自動で再開します。
   - トレイ画面から 1 クリックで、サービスを有効化できます（UAC 1 回と、既存データの移行）。

## 2. セキュリティ（LocalSystem 常駐のための多層防御）

外部ネットワークからの遮断と認証は [protocol](../../protocol/ARCHITECTURE.md) の「ネットワーク境界と認証」を参照してください。ここでは、ローカル権限昇格（LPE）への対策を記します。

- **管理者限定ストレージ**: 証明書（`host.pfx`、`MachineKeySet`）、登録済み端末、サービス設定、サービス用ツール（`ffmpeg.exe` / `viiper.exe`）は、`%ProgramData%\PocketFitRemote` に置きます。`SYSTEM` と `Administrators` だけが書き込めます（データルートは管理者のみ読み取り可）。
- **信頼済みバイナリの固定**: サービスワーカーは、`ProgramData\PocketFitRemote\tools` または `Program Files` 配下の、非リパースポイントの実行ファイルだけを起動し、IPC 経由の任意パス指定を受け付けません。FFmpeg / VIIPER のセットアップは、ハードコードした公式 URL と固定の SHA-256 検証を通して行います。
- **IPC 名前付きパイプの ACL と特権分離**: SDDL で `Network` / `Anonymous` を明示的に拒否し、`SYSTEM`・`Administrators`・ローカル対話セッション（`Interactive`）だけを許可します。そのうえで、ワーカー側で接続元のトークン（`RunAsClient`）と、プロセスの実体パス・セッション ID（`GetNamedPipeClientProcessId` + `QueryFullProcessImageNameW`）を検証します。同一バイナリの通常権限トレイ UI に許可するのは、`status`（PIN・承認 ID を秘匿）、`reject`、`disconnect`、`stop`、設定を変えない `start` だけです。`approve`（High-IL の確認ダイアログ付き）、`forget_device`、`new_pin`、設定変更、ツール導入は、管理者への昇格（High IL と有効な `Administrators`）が必須です。新規ペアリングの承認は、`Default` デスクトップ上でのみ受け付けます。

## 3. 映像パイプライン

- **キャプチャ**: `ddagrab`（DXGI Desktop Duplication）を優先します。等倍かつ NVIDIA GPU のときは D3D11 のゼロコピー、縮小時は NV12 転送で PCIe の負荷を減らします。`ddagrab` が使えない環境では `gdigrab` へフォールバックします（`gdigrab` は出力レートを制限しないため、`fps` フィルターで要求 FPS に固定します）。配信するモニターは、DXGI で列挙して選びます。NVENC でエンコーダーが NVIDIA ではないアダプター 0 のモニター（内蔵 GPU + NVIDIA のノート PC）を取るときは、`-init_hw_device` / `-filter_hw_device` を渡しません。渡すと NVENC に別ベンダーの D3D11 デバイスが渡り、`OpenEncodeSessionEx failed: no encode device` で失敗するためです（`VideoCapture.DdaNeedsOwnDevice`）。この経路は映像を CPU メモリへダウンロードします。
- **エンコード**: NVENC / AMF / QSV / CPU で、**AV1（IVF）/ HEVC / H.264（FLV）** を、フレーム単位で即時に送出します。AV1 は NVENC のみ、HEVC は `hevc_nvenc` / `hevc_amf` / `hevc_qsv` に対応します（`VideoCapture.HevcEncoderName`）。`av1_nvenc` と HEVC エンコーダーは、自動プローブしてフォールバックします。キーフレーム間隔は `keyframe_interval_ms`（既定 1000 ms）から GOP 長を計算します。
- **自動ビットレート**: `AdaptiveVideoRate` が、回線状況に応じてビットレートを調整します。
- **NVENC サブフレーム転送**: 試験設定を有効にしたセッションで、NVIDIA GPU の DXGI Desktop Duplication と NVENC のサブフレーム読み出しを使います（H.264 / HEVC / AV1 に対応）。
  - DXGI のハードウェアカーソル情報（`COLOR` / `MASKED_COLOR` / `MONOCHROME`）を、D3D11 のピクセルシェーダーでフレームに合成します。
  - H.264 / HEVC は 4 スライス、AV1 は 1×4 タイルで圧縮し、読み出せた分から転送します。
  - イベント駆動キャプチャ（`--event-capture`）では、周期の 85% ガードの後に `AcquireNextFrame(16)` で画面の更新を待ち、描画完了からの位相ずれを抑えます。
  - 対応するヘルパー（`PocketFitNvenc.exe`）を起動できない場合や、セキュアデスクトップでは、FFmpeg のフレーム転送を使います。
  - UDP では、読み出しのたびに既存のシャードと FEC の処理を適用し、UDP×2 では両回線へ送ります。
- **UDP メディア転送**: 映像フレームを 1280B のシャードに分け、8:1 のインターリーブ XOR FEC とマイクロペーシングを適用します。ホストは、大きな映像データの UDP 送信をバーストで区切ります。UDP が未確立のとき、または UDP の送信に失敗したときは、TLS/TCP にフォールバックします。USB-C 直接接続では、全通信が TLS/TCP を通ります。
- **キーフレーム要求**: Android からの要求を、直接 NVENC で配信中は、サブフレームヘルパーへ伝えてキーフレームを作らせます。

## 4. 音声パイプライン

- **取り込み**: WASAPI Loopback で、48 kHz のステレオを取り込みます。イベント同期、MMCSS `Pro Audio`、5 ms バッファを使い、非対応のときは既定のループバックにフォールバックします。
- **圧縮**: 既定では、`Concentus` で Opus 5 ms（128 kbps）に圧縮します。旧ホストや旧クライアントとは 10 ms で互換を取ります。Opus をオフにすると、`PcmAudioFramer` で 5 ms（960 B）に切り出し、`udppcm` で合意した場合は UDP / UDP×2 で直接送ります。
- **送出**: UDP 音声は、WASAPI のキャプチャコールバックから、スレッドセーフな `UdpMediaSession.TrySendAudioPacket` へ直接送り、映像バースト間の待ちを最小にします。映像と音声には、独立した送信キューがあります。
- **PC スピーカーの消音**: 配信中は、無音の仮想再生デバイス（`Steam Streaming Speakers`、VB-Cable など）へ既定の再生先を一時的に切り替えます（`AudioRouting`、`IPolicyConfig`）。終了時に、コンソール・マルチメディア・通信のロールごとに、元の既定出力を復元します。

## 5. エンコーダーの自動検出と負荷の目安

トレイ UI にも表示します。

- **GPU ベンダーの自動フィルタ**: `DxgiDisplay.DetectAvailableEncoders()` が、DXGI のハードウェアアダプター（ソフトウェアアダプターを除く）の `VendorId`（NVIDIA `0x10DE` / AMD `0x1002` / Intel `0x8086`）を検出します。搭載していない GPU のエンコーダーは `HostForm` の選択肢から外し、既定値と `ServiceWorker.SanitizeSettings()` も、搭載している GPU の最善の候補に自動で調整します。
- **負荷の高い順**: `CPU (H.264 / libx264)`（CPU 使用率と発熱が最大）＞ `AMD AMF` / `Intel Quick Sync`（GPU 専用のメディアエンジンを使用。H.264 / HEVC。別 GPU 構成ではコピー負荷あり）＞ `NVIDIA NVENC`（GPU 専用のエンコード回路と、等倍時のゼロコピーで、3D GPU・CPU への影響が最小。AV1 / HEVC / H.264 すべてに対応）。
- **NVIDIA 非搭載の PC（AMD / Intel）**: NVENC、AV1、D3D11 ゼロコピーだけが無効になります（Android が AV1 を優先して接続しても、自動で HEVC または H.264 にフォールバックします）。DXGI の `ddagrab`、Opus 10 ms の音声圧縮、UDP `47992`（AES-256-GCM + XOR FEC）、Xbox 360 の振動、Windows サービス（UAC / ロック画面）は、通常どおり使えます。

## 6. 主要モジュール

- **配信・コア**: `HostRuntime`、`HostState` + `PeerThrottleTable`、`RemoteSession`、`AudioRouting`、`OpusAudioEncoder`
- **映像・転送**: `VideoCapture` + `VideoStreamDemuxer`、`DxgiDisplay`、`AdaptiveVideoRate`、`UdpMediaSession`、`DesktopProcess`、`StreamHelpers`、`Wire`、`windows-host/nvenc-subframe/main.cpp`
- **サービス・IPC・セキュリティ**: `ServiceProtocol`（DTO/定数）、`ServiceIpc`（Server/Client、パイプ ACL）、`CallerIdentity`（トークン/PID/実行ファイルの検査）、`WindowsServiceHost`、`ServiceInstaller`、`HostStorage`、`TrustedDevices`、`FirewallSetup`、`UsbAdbBridge`
- **トレイ（`windows-tray/`）**: `Program`、`ServiceWorker`、`HostForm`（`.cs` / `.Settings.cs` / `.Hosting.cs` / `.Status.cs`: 上部のステータスヘッダー、承認バナー、4 タブ構成）、`MobileHotspot`、`UiBuilder`、`TrayDialogs`、`EncoderPresentation`、`BinaryUpdateWatcher`、`TrayHelpers`、`TraySettings`、`FfmpegSetup`、`ViiperSetup`

配信開始時に、Android の `RemotePrefs` と Windows の `ServiceSettings` を読み込み、再試行、並べ替え、UDP 送信、ABR、VIIPER の設定を適用します。サービスモードの Windows 設定は、`%ProgramData%\PocketFitRemote\service-settings.json` に保存します。設定値と診断ログの見方は、[USER_GUIDE](../../../user/USER_GUIDE.md#詳細調整) を参照してください。
