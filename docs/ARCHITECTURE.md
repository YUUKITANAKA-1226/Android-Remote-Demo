# Pocket Fit Remote アーキテクチャ・セキュリティ設計

本書は、Pocket Fit Remote の現行システム構成（Windows サービス化・セキュアデスクトップ対応・VIIPER 仮想入力・セキュリティ境界・通信プロトコル）の設計要点をまとめた資料です。

---

## 1. Windows 側構成（単一実行ファイル・モード分離）

Windows 配布物 `PocketFitRemote.exe` は単一バイナリのまま起動引数で役割を分離しています。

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

### 各コンポーネントの役割
1. **Windows サービス（`PocketFitRemoteService` / `--service`）**
   - Session 0 で `LocalSystem` として常駐し、`WTSGetActiveConsoleSessionId()` と `SERVICE_CONTROL_SESSIONCHANGE` を監視。
   - アクティブなコンソールセッションへ `LocalSystem` トークン（`TokenSessionId` 切替）で `--worker` を起動・維持する（ログオン前のロック画面でも稼働）。
   - 起動時に `%ProgramData%\PocketFitRemote` の ACL とプライベート LAN 限定のファイアウォール規則を冪等に適用。
2. **セッションワーカー（`--worker`）**
   - アクティブセッション内で `LocalSystem` 権限として動作し、DXGI / WASAPI / `Default`・`Winlogon` デスクトップへアクセス。
   - 映像キャプチャは `Default` ↔ `Winlogon` の切替を検知すると接続を切らずに `CreateProcessW (lpDesktop)` で FFmpeg を自動再起動（`ddagrab` が `Winlogon` で未出力なら `gdigrab` へフォールバック）。
   - タッチ絶対座標等の `SendInput` は専用スレッドで `OpenInputDesktop` → `SetThreadDesktop` 追従を行い、UAC 承認・ロック画面 PIN 入力を通す。
3. **トレイ UI（一般ユーザーセッション）**
   - ローカル専用名前付きパイプ `\\.\pipe\PocketFitRemote.Service` 経由でワーカーを制御。
   - USB-C 接続用の `UsbAdbBridge`（`adb reverse tcp:47990 tcp:47990`）はユーザー側で実行し、`LocalSystem` がユーザー領域の `adb.exe` を直接起動しない構成にしている。

---

## 2. セキュリティモデル（外部 NW 遮断＋ローカル権限昇格対策）

`LocalSystem` 常駐に伴うリスクを抑えるため、多層防御を適用しています。

### 外部ネットワークからの遮断
- **受信 IP 制限**: `HostNetwork.IsLocal` でプライベート IPv4（RFC 1918 / Link-Local / Loopback）以外の接続・UDP 探索を拒否。
- **Windows ファイアウォール**: サービス導入時に TCP 47990 / UDP 47991（探索）/ UDP 47992（暗号化メディア転送）の受信許可を **プライベートプロファイルかつ `LocalSubnet` のみ**に限定（パブリック Wi-Fi や外部サブネットは遮断）。
- **認証・暗号化**: TLS 1.2 / 1.3 上で ECDSA P-256 鍵によるチャレンジ・レスポンス認証＋4 桁確認コード承認（`TrustedDevices` 登録後は自動接続）。Wi-Fi/LAN 配信時の UDP 47992 メディア転送では、TLS セッションごとに 256-bit ランダム鍵と 64-bit セッション ID を交換し、全パケットを **AES-256-GCM**（方向別ノンス空間＋スライディングリプレイ保護）で認証暗号化する。
- **ロック画面保護**: `Default` 以外のデスクトップ（ロック画面・サインイン画面）中は **登録済み端末のみ接続許可**とし、新規ペアリングや承認を拒否。

### ローカル権限昇格（LPE）対策
- **管理者限定ストレージ**: 証明書（`host.pfx`, `MachineKeySet`）、登録済み端末、サービス設定、サービス用ツール（`ffmpeg.exe` / `viiper.exe`）は `%ProgramData%\PocketFitRemote` に配置し、`SYSTEM`・`Administrators` のみ書込可（データルートは管理者のみ読取可）。
- **信頼済みバイナリ固定**: サービスワーカーは `ProgramData\PocketFitRemote\tools` または `Program Files` 配下の非リパースポイント実行ファイルのみ起動し、IPC 経由の任意パス指定を受け付けない。セットアップ取得時は固定 SHA-256 を検証。
- **IPC 名前付きパイプ ACL と特権分離**: SDDL で `Network` / `Anonymous` を明示拒否し、`SYSTEM`・`Administrators`・ローカル対話セッション（`Interactive`）のみ許可したうえで、ワーカー側で接続元トークン（`RunAsClient`）とプロセス実体パス・セッション ID（`GetNamedPipeClientProcessId` + `QueryFullProcessImageNameW`）を検証する。同一バイナリの通常権限トレイ UI には `status`（PIN・承認 ID を秘匿）・`reject`・`disconnect`・`stop`・設定無変更の `start` のみ許可し、`approve`（High-IL 確認ダイアログ付き）・`forget_device`・`new_pin`・設定変更・ツール導入は管理者昇格（High IL + 有効な `Administrators`）を必須としている。

---

## 3. 仮想入力（VIIPER + `usbip-win2`）と自動復旧

- **構成**: Windows ホストが公式 `viiper.exe` を別プロセスとして起動し、MIT ライセンスの `Viiper.Client` 経由で同一仮想 USB バス上に **Xbox 360 (`XInput`) / USB マウス / USB キーボード** を生成。カーネル USB ドライバ（署名済み `usbip-win2`）経由のため、ゲーム画面や UAC 画面でも入力が通る。
- **非公開起動**: `--usb.addr=127.0.0.1:<port>`、`--api.addr=127.0.0.1:<port>`、`--api.require-local-host-auth`、`--no-tray`、`--update-notify=none` を必ず指定し、LAN には一切公開しない。
- **安定化・自動復旧**:
  - Xbox 360 の振動出力（2B）とキーボード LED 出力（1B）を `OnOutput` で常時ドレインし、ゲーム中の振動によるバッファ詰まりを防止すると同時に、振動値（左右モーター強度）を配信経路および Bluetooth RFCOMM（`PFR-RFCOMM3`）経由で Pocket Fit の `VibratorManager` へフィードバックする。
  - `OnDisconnect` や送信失敗時はログを記録して壊れたデバイスを破棄し、`xbox360` の自動再アタッチ（サーバー不調時は `SharedVirtualGamepad` による透過再起動）を行う。
  - Xbox 360 ゲームパッドは 750 ms 以上の無通信時にニュートラル送信で押しっぱなしを防止（USB マウス・キーボードの長押しは定期 Ping では解放せず、セッション切断時に `ReleaseAllAsync` で全仮想デバイスを確実に解放）。

---

## 4. 映像・音声・入力パイプラインの要点

- **映像**: `ddagrab`（等倍＋NVIDIA GPU 時は D3D11 ゼロコピー、縮小時は NV12 転送で PCIe 負荷削減）→ NVENC / AMF / QSV / CPU（**AV1 [IVF] / HEVC / H.264 [FLV]** の即時フレーム送出、`av1_nvenc` / `hevc_nvenc` は自動プローブ＋フォールバック）。回線状況に応じた自動ビットレート調整（`AdaptiveVideoRate`）にも対応。Android 側は `MediaCodec` の低遅延設定（`KEY_LOW_LATENCY` / `KEY_PRIORITY=0` / `KEY_OPERATING_RATE`、Qualcomm `c2.qti.av1.decoder.low_latency` 等を優先）と受信バッファ再利用で描画遅延と GC スパイクを抑制。
- **Wi-Fi メディア転送（UDP 47992）**: LAN/Wi-Fi 接続時（USB-C ループバックを除く）は、大容量の映像フレームを **1280B シャード分割＋8:1 インターリーブ XOR FEC パリティ＋マイクロペーシング** で AES-256-GCM 暗号化 UDP 送信し、TCP の Head-of-Line Blocking による遅延スパイクと Wi-Fi バースト欠損（連続パケットロス）の両方を抑える。一方、低帯域（128 kbps）の Opus 音声は信頼性の高い TLS/TCP 経路で送ることで音切れ（underrun）をゼロに抑える。UDP 到達前は映像も自動で TLS/TCP にフォールバックする。
- **音声**: WASAPI Loopback（48 kHz ステレオ、Opus 有効時は 10 ms バッファ）。既定では pure C# の `Concentus` により **Opus 低遅延 10 ms（128 kbps）** へ圧縮し、非圧縮 PCM（1.54 Mbps）比で約 92% の Wi-Fi 帯域を映像に譲る。Android 側は内蔵 `MediaCodec`（`audio/opus`）でデコード後、独立スレッドの `AudioTrack` で再生（開始バッファ長 20〜120 ms）。任意で無音仮想デバイスへ一時切替して PC スピーカーを消音。
- **入力**:
  - 配信中・入力専用画面ともに `ControlQueue` で送信を共通化。ゲームパッドのボタン・十字キー遷移は上書きせず順番どおり送信し、スティック連続値のみ最新状態へ統合。
  - `START + SELECT` 同時長押し（0.55 秒）でマウス ⇄ ゲームパッド切替（`ACTION_UP` 欠落時も次回押下またはタイムアウトでロック解除）。
  - 配信経路は `Wire` の単一バッファ送信（5B ヘッダ＋ペイロード）で TLS レコード数を最小化。

---

## 5. プロトコル仕様・主要モジュール対応表（Windows v1.3.15 / Android v0.29）

後続の開発・保守（別エージェントへの引き継ぎ含む）向けの最新プロトコル要点です。

### 主要モジュール構成
- **Android (`android-client/src/main/java/io/pocketfit/remote/`)**:
  - 画面・UI 制御: `MainActivity`（ライフサイクル・オーケストレーション）、`PlaybackOverlayController`（映像表示・HUD・右上モードバッジ・トースト）、`BluetoothController`（RFCOMM/HID 接続・権限管理）、`MouseMappingDialog` / `SettingsDialogs` / `UiKit` / `RemotePrefs`、`VirtualKeyboardOverlay`
  - 入力処理: `PadInput`（コントローラー入力・マウスエミュレーション）、`MouseMapping`（十字・WASD 1・WASD 2 の通常／RT 長押しと WASD の LT 長押しの割り当て）、`InputTransport`（Stream/RFCOMM/HID 経路統合）、`TouchInput`、`ControllerMenuNavigation`、`HapticFeedback`、`HidService`、`RfcommClient`
  - 配信メディア: `StreamClient`、`StreamMedia`、`StreamStats`、`StreamAudio`、`UdpMediaReceiver`、`HostDiscovery`、`SessionLogStore`、`Wire`、`ControlQueue`、`DeviceKeys`
- **Windows ホスト (`windows-host/`)**:
  - 配信・入力コア: `HostRuntime`、`HostState` + `PeerThrottleTable`、`RemoteSession`、`InputRouter`、`RfcommHost`、`WindowsInput`、`ViiperGamepad` + `HidKeyMapper`、`VirtualGamepad`、`AudioRouting`、`OpusAudioEncoder`
  - 映像・転送: `VideoCapture` + `VideoStreamDemuxer`、`DxgiDisplay`、`AdaptiveVideoRate`、`UdpMediaSession`、`DesktopProcess`、`StreamHelpers`、`Wire`
  - サービス・IPC・セキュリティ: `ServiceProtocol`（DTO/定数）、`ServiceIpc`（Server/Client・パイプ ACL）、`CallerIdentity`（トークン/PID/実行ファイル検査）、`WindowsServiceHost`、`ServiceInstaller`、`HostStorage`、`TrustedDevices`、`FirewallSetup`、`UsbAdbBridge`
- **Windows トレイ (`windows-tray/`)**:
  - `Program`、`ServiceWorker`、`HostForm`（`.cs` / `.Settings.cs` / `.Hosting.cs` / `.Status.cs`）、`UiBuilder`、`TrayDialogs`、`EncoderPresentation`、`BinaryUpdateWatcher`、`TrayHelpers`、`TraySettings`、`FfmpegSetup`、`ViiperSetup`

### ポートとファイアウォール境界
| ポート | 用途 | 暗号化・認証 | ファイアウォール範囲 |
| --- | --- | --- | --- |
| TCP `47990` | 認証・制御・入力・振動・USB 配信・UDP フォールバック | TLS 1.2/1.3 + ECDSA P-256 | Private Profile / `LocalSubnet` |
| UDP `47991` | LAN 自動検出（`PFR-DISCOVER1` / `PFR-HOST1`） | プライベート IP 制限 | Private Profile / `LocalSubnet` |
| UDP `47992` | Wi-Fi 低遅延メディア転送（映像シャード＋XOR FEC）※Opus 音声は TCP 47990 固定 | セッション鍵 AES-256-GCM + スライディングリプレイ保護 | Private Profile / `LocalSubnet` |

### `Wire` パケット種別（`windows-host/Wire.cs` ↔ `android-client/.../Wire.java`）
- `Hello (1)` / `Ready (2)` / `Video (3)` / `Audio (4)` / `Pointer (5)` / `Error (6)` / `Ping (7)` / `Pong (8)` / `Gamepad (9)` / `Challenge (10)` / `Proof (11)` / `Paired (12)` / `PairingRequired (13)` / `Keyboard (14)` / `NetworkFeedback (15)` / `VideoRate (16)` / **`Rumble (17)`**（2B: `[left, right]`） / **`KeyframeRequest (18)`**（0B）
- **RFCOMM 入力プロトコル**: `PFR-RFCOMM4` は `Pong` の 1 バイトで仮想 Xbox パッドの準備状態（`0` または `1`）を通知します。旧ホストには `PFR-RFCOMM3`（`Rumble` 対応）、`PFR-RFCOMM2`、`PFR-RFCOMM1` の順で接続します。

### `PFR2` ハンドシェイク拡張と `READY` 応答
- **クライアント要求（機能トークン、`+` 区切り）**: `av1` / `hevc` / `h264`、`abr`、`opus`、`udp`、`rumble`（旧ホストが拒否した場合は自動で互換フォールバック再接続）。
- **ホスト応答（`READY`）**:
  - 0〜6 行目: `width`, `height`, `audioRate`, `channels`, `fps`, `monitorCount`, `activeMonitor`
  - 7 行目: 確定コーデック（`av1` / `hevc` / `h264`）
  - 8 行目: `+` 区切りの有効機能（`abr`, `opus`, `rumble`, `udp=<port>:<sessionIdHex8B>:<keyBase64Url_32B>`）

### UDP `47992` パケット構造（`UdpMediaSession.cs` ↔ `UdpMediaReceiver.java`）
- **外側フレーム**: `[0..7] sessionId (8B)` + `[8..15] nonceCounter (uint64 BE)` + `AES-256-GCM 暗号文` + `GCM Tag (16B)`
  - AAD = 先頭 16B、Nonce (12B) = `sessionId[0..3]` + `nonceCounter (8B BE)`
  - ノンス空間分離: クライアント送信は MSB = `1`、ホスト送信は MSB = `0`
- **平文種別**:
  - `1 (KindHello)`: 1B（クライアント → ホストの到達確認・2 秒ごとのキープアライブ）
  - `2 (KindAudio)`: `[0]=2`, `[1..4]=audioSeq (uint32 BE)`, `[5..]=Opus パケット (10ms / 128kbps)`
  - `3 (KindVideoData)`: `[0]=3`, `[1..4]=frameId`, `[5..6]=shardIdx`, `[7..8]=totalShards`, `[9..10]=fecGroupSize (8)`, `[11..14]=frameTotalLen`, `[15..]=データ (最大 1280B)`
  - `4 (KindVideoFec)`: `[0]=4`, `[1..4]=frameId`, `[5..6]=groupIdx`, `[7..8]=totalShards`, `[9..10]=fecGroupSize (8)`, `[11..14]=frameTotalLen`, `[15..]=1280B インターリーブ XOR パリティ`（シャード `s % numGroups == groupIdx` をカバーし、連続 `numGroups` パケットまでの Wi-Fi バースト欠損を即時復元）

### エンコーダー自動検出と負荷の目安（Windows トレイ UI にも表示）
- **GPU ベンダー自動フィルタ**: `DxgiDisplay.DetectAvailableEncoders()` が DXGI のハードウェアアダプター（ソフトウェアアダプター除外）の `VendorId`（NVIDIA `0x10DE` / AMD `0x1002` / Intel `0x8086`）を検出し、非搭載 GPU のエンコーダーは `HostForm` の選択肢から除外、既定値と `ServiceWorker.SanitizeSettings()` も搭載 GPU の最善候補へ自動調整する。
- **負荷が高い順**: `CPU (H.264 / libx264)`（CPU 使用率・発熱が最大） ＞ `AMD AMF` / `Intel Quick Sync`（GPU 専用メディアエンジン使用・H.264、別 GPU 構成時はコピー負荷あり） ＞ `NVIDIA NVENC`（GPU 専用エンコード回路＋等倍時ゼロコピーで 3D GPU・CPU 影響最小、**AV1 / HEVC / H.264 全対応**）。
- **NVIDIA 非搭載 PC（AMD / Intel）での動作**: NVENC・AV1/HEVC・D3D11 ゼロコピーのみ無効（Android 側が AV1/HEVC 優先のまま接続しても自動で H.264 にフォールバック）。DXGI `ddagrab`・Opus 10ms 音声圧縮・UDP `47992` (AES-256-GCM + XOR FEC)・Xbox 360 振動・Windows サービス（UAC/ロック画面）はすべて通常どおり利用可能。
