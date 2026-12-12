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
- **自動ビットレート**: `AdaptiveVideoRate` が、回線状況に応じてビットレートを調整します。さらに混雑が続くときは、適応ティア（`AdaptiveTier`、§7 参照）が FPS・解像度を一段ずつ下げます。
- **NVENC サブフレーム転送**: 試験設定を有効にしたセッションで、NVIDIA GPU の DXGI Desktop Duplication と NVENC のサブフレーム読み出しを使います（H.264 / HEVC / AV1 に対応）。
  - DXGI のハードウェアカーソル情報（`COLOR` / `MASKED_COLOR` / `MONOCHROME`）を、D3D11 のピクセルシェーダーでフレームに合成します。
  - H.264 / HEVC は 4 スライス、AV1 は 1×4 タイルで圧縮し、読み出せた分から転送します。
  - イベント駆動キャプチャ（`--event-capture`）では、周期の 85% ガードの後に `AcquireNextFrame(16)` で画面の更新を待ち、描画完了からの位相ずれを抑えます。
  - 対応するヘルパー（`PocketFitNvenc.exe`）を起動できない場合や、セキュアデスクトップでは、FFmpeg のフレーム転送を使います。
  - UDP では、読み出しのたびに既存のシャードと FEC の処理を適用し、UDP×2 では両回線へ送ります。
- **UDP メディア転送**: 映像フレームを 1280B のシャードに分け、インターリーブ XOR FEC とマイクロペーシングを適用します。FEC のグループサイズは適応型 FEC（§7 参照）で 4〜16 のあいだで変わります。ホストは、大きな映像データの UDP 送信をバーストで区切ります。UDP が未確立のとき、または UDP の送信に失敗したときは、TLS/TCP にフォールバックします。USB-C 直接接続では、全通信が TLS/TCP を通ります。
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
- **映像・転送**: `VideoCapture` + `VideoStreamDemuxer`、`DxgiDisplay`、`AdaptiveVideoRate`、`AdaptiveTier`、`AdaptiveFec`、`NetworkProbe`、`UdpMediaSession`、`DesktopProcess`、`StreamHelpers`、`Wire`、`windows-host/nvenc-subframe/main.cpp`
- **サービス・IPC・セキュリティ**: `ServiceProtocol`（DTO/定数）、`ServiceIpc`（Server/Client、パイプ ACL）、`CallerIdentity`（トークン/PID/実行ファイルの検査）、`WindowsServiceHost`、`ServiceInstaller`、`HostStorage`、`TrustedDevices`、`FirewallSetup`、`UsbAdbBridge`
- **トレイ（`windows-tray/`）**: `Program`、`ServiceWorker`、`HostForm`（`.cs` / `.Settings.cs` / `.Hosting.cs` / `.Status.cs`: 上部のステータスヘッダー、承認バナー、4 タブ構成）、`MobileHotspot`、`UiBuilder`、`TrayDialogs`、`EncoderPresentation`、`BinaryUpdateWatcher`、`TrayHelpers`、`TraySettings`、`FfmpegSetup`、`ViiperSetup`

配信開始時に、Android の `RemotePrefs` と Windows の `ServiceSettings` を読み込み、再試行、並べ替え、UDP 送信、ABR、VIIPER の設定を適用します。サービスモードの Windows 設定は、`%ProgramData%\PocketFitRemote\service-settings.json` に保存します。設定値と診断ログの見方は、[USER_GUIDE](../../../user/USER_GUIDE.md#詳細調整) を参照してください。

## 7. 弱い回線での配信品質維持

プロトコル全体の概要は [protocol/ARCHITECTURE.md](../../protocol/ARCHITECTURE.md#8-弱い回線での配信品質維持) を参照してください。ここではホスト側の実装をまとめます。

### 適応ティア（`AdaptiveTier.cs`）

配信中に回線が混雑したら、FPS と解像度を一段ずつ下げる仕組みです。ABR（ビットレートのみ）では足りない大幅な回線悪化に対応します。

- **はしご**: 上限（事前診断適用前のユーザー指定値）から一段ずつ下がります。1080p60 → 1080p30 → 900p30 → 720p30 → 540p30 → 480p30（1080p30 開始なら 1080p30 から、720p60 開始なら 720p60 → 720p30 → 540p30 → 480p30、1440p60 開始なら 1440p60 → 1440p30 → 1080p30 → …）。下限は 480p30 です。
- **信号**: Android の `NetworkFeedback`（16 バイト形式）にある `lostPermille`（FEC・再送のあとで復元できなかったフレームの割合、1000 分率）が主信号です。10‰超が軽度、100‰超が深刻です。到着 FPS が目標の 80% 未満、RTT が 50 ms 以上または基準値より 30 ms 以上の増加、送信キューの詰まりも信号になります。ゲーム自体の描画 FPS が低いことを混雑と誤認しないよう、ロス率・到着・RTT の判定はキャプチャ FPS が目標の 85% 以上のときだけ有効です。ABR が有効なときだけ動きます。
- **タイミング**: 軽度は 2 標本連続（約 4 秒）で 1 段階下げ、深刻は 1 標本（約 2 秒）で最大 2 段階下げます。段階を変えたあとは 4 秒のクールダウンがあります。回復は 15 標本連続（約 30 秒）安定してから 1 段階上げます。上げるには `lostPermille` が 10‰以下に戻っていることも条件です。段階上げから 30 秒以内にまた混雑したら、1 段階ではなく 2 段階下げます。
- **切り替え**: `VideoCapture.Fit` で取り込みサイズを変え、エンコーダーを再起動します（キャプチャは止めません）。切り替え前に `VideoFormat (28)` を送り、新しいフォーマットの最初のキーフレームから始めます。送信カウンタ（nonce の元）は再構成時もリセットしません。
- **失敗時の復帰**: 切り替え後に 2 回連続でフレームが出なければ、前の段階に戻します。戻した段階上げは、再発の記録から消します（往復を防ぐため）。
- **ABR との統合**: ABR のビットレート上限を、現在の段階のビットレートに付け替えます（段階表どおり）。段階が変わると ABR もその段階から始めます。

なぜ `lostPermille` を主信号にしたか：適応型 FEC と選択的再送が効くと、到着 FPS は下がらないまま欠けたフレームだけが増えます。2026-12-12 の実機確認では、ロス 5% で到着 43〜60 fps・RTT 3〜6 ms のまま、欠が 1 分で 1258→3353 に増えました。到着 FPS だけでは混雑を検知できません。

なぜ上げるのを遅くしたか：以前は約 10 秒で上げていましたが、ロス 5%・1440p90 の実機確認でハンチングが起きました。1 段下がると欠率が 0‰ になり、約 10 秒でまた上がって、また下がる、を約 3.5 分で 16 回繰り返し、解像度まで下がりませんでした。回復を約 30 秒に延ばし、再発時は 2 段階下げるようにしてからは、欠の増加が約 9 分の 1 になりました。

### 事前回線診断（`NetworkProbe.cs`）

接続前に、実際の配信経路を測ります。HELLO の `probe` トークンでプローブ専用セッションを開始します。ホストは READY を返しますが、映像キャプチャは行わず、入力・プローブ処理だけを動かします。

- **測定**: 段階は 1 / 2 / 4 / 6 / 8 / 10 / 15 / 20 / 30 Mbps、各 2 秒（約 18 秒）。1200B のパケットをペーシング送信します。ロス率 1% 未満を満たす最高の段階を安定帯域とし、映像ビットレートは安定帯域の 67% を推奨します。
- **注意**: 診断パケットはロス再現・帯域制限の対象外です。診断中はホストがプローブ処理で TCP をブロックするため、RTT が「-」になることがあります。Tailscale の P2P／DERP 判別は未実装です。

### 適応型 FEC（`AdaptiveFec.cs`）

FEC のグループサイズを 4・6・8・12・16 のあいだで調整します。`lostPermille` が 10‰超で 1 段階小さく（冗長度を上げ）、5 標本連続でクリーンなら 1 段階大きくします。最大で 4 秒に 1 段階まで。Android はホストが `adfec` を広告しているときだけ、16 バイトの `NetworkFeedback`（RTT + 到着 FPS + `lostPermille` + `recoveredPermille`）を送ります。

### 選択的再送

ホストが直近 16 フレームを保持し、Android の `RetransmitRequest (27)`（TCP 経由、最大 8 シャード）に応じて、要求されたシャードだけ通常の暗号化 UDP 経路で再送します。

### パケットペーシング

映像のバースト送信を、1 パケットずつ均等間隔に切り替えられます（`udp_per_packet_pacing`、既定オフ）。平均速度は同じです。トレイ UI にはありません。

### 検証用の設定（ロス再現・帯域制限）

`%ProgramData%\PocketFitRemote\service-settings.json` に書くテスト専用設定です。接続のたびに読み直します（サービスの再起動は不要）。

- **`udp_drop_percent`**（0〜50、既定 0）: 送信する UDP メディアパケットを、指定した割合でランダムに落とします。パケットを落としてもシーケンスと nonce は進むため、ロスとして検出されます。診断パケットは落としません。
- **`udp_bandwidth_limit_kbps`**（0〜50000、既定 0＝制限なし）: 送信量に上限を設けます。トークンバケット方式で、足りない分はパケットを落とさず待ちます。送信キューが詰まるため、適応ティアが段を下げます。診断パケットは制限の対象外です。実用範囲は 1000〜20000 kbps です。

ロス再現はランダムな単発ロスで、FEC と再送が直しやすいため、段が解像度まで下がりにくいことが実機で確認されています。解像度まで下げるには、帯域制限で送れる量そのものを絞るのが確実です。
