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
   - USB-C 接続用の `UsbAdbBridge` はユーザーセッションで ADB を実行する。対象端末へ `adb reverse tcp:47990 tcp:47990` を設定し、以降は `reverse --list` で確認して消失時に再設定する。トンネルを確立できた端末を **USB-C 準備完了** の台数に含める。
   - `MobileHotspot` は配信待ち受けと自動起動設定に合わせて Windows のモバイルホットスポットを制御する。自動起動が有効な間は約 15 秒間隔で再確認し、Windows の省電力などで停止した場合に起動を試みる。設定は待ち受け中にも適用され、アプリが起動したホットスポットを停止対象とする。

---

## 2. セキュリティモデル（外部 NW 遮断＋ローカル権限昇格対策）

`LocalSystem` 常駐に伴うリスクを抑えるため、多層防御を適用しています。

### 外部ネットワークからの遮断
- **受信 IP 制限**: `HostNetwork.IsLocal` でプライベート IPv4（RFC 1918 / Link-Local / Loopback）以外の接続・UDP 探索を拒否。
- **Windows ファイアウォール** の通常 LAN 規則は TCP 47990 / UDP 47991 / UDP 47992 をプライベートプロファイルの `LocalSubnet` に許可する。サービスの配信ワーカーは、配信を待ち受けるホットスポットが稼働している間、同じポートに Public プロファイルの無線向け規則を追加する。対象 EXE、ホットスポット側のローカル IPv4（探索にはブロードキャストも含む）、接続元のホットスポットサブネットを指定し、ホットスポットや配信待ち受けの停止時に削除する。
- **認証と暗号化** は TLS 1.2 / 1.3 上で行う。ECDSA P-256 鍵によるチャレンジ・レスポンス認証と初回の 4 桁確認コード承認を使い、`TrustedDevices` 登録後は再承認を省く。UDP メディア用の 256-bit ランダム鍵と 64-bit セッション ID は TLS 上で交換し、UDP パケットを **AES-256-GCM** で認証暗号化する。
- **ホットスポットの接続情報** は、証明書指紋でホストを確認した TLS 接続上で、端末鍵の認証と `TrustedDevices` の登録確認を通過した端末に返す。UDP 探索応答に含まれる接続情報はホットスポットの状態・IPv4・SSID まで。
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
  - Xbox 360 の振動出力（2B）とキーボード LED 出力（1B）を `OnOutput` で常時ドレインし、ゲーム中の振動によるバッファ詰まりを防止する。左右モーターの強度は配信経路または Bluetooth RFCOMM（`PFR-RFCOMM3` 以降）経由で Pocket Fit のバイブレーションに反映する。
  - `ViiperGamepad` は送信完了を起点に Xbox 360 ボタンおよび `LT` / `RT` トリガー（しきい値 30 以上）の押下を設定時間（既定 20 ms・解放遅延処理は既定有効）だけ保ち、同じ入力の再押下前には解放状態を最低 8 ms 保つ。USB キーボード・マウスボタンの切り替えにも最小保持（12 ms / 解放 8 ms）を適用し、Wi-Fi TCP バースト時の上書き抜けを防ぐ。時間の計測は単調時計を使い、短い待機には Windows の高精度タイマーを使う。
  - `OnDisconnect` や送信失敗時はログを記録して壊れたデバイスを破棄し、`xbox360` の自動再アタッチ（サーバー不調時は `SharedVirtualGamepad` による透過再起動）を行う。
  - Xbox 360 ゲームパッドは 750 ms 以上の無通信時にニュートラル送信で押しっぱなしを防止（USB マウス・キーボードの長押しは定期 Ping では解放せず、セッション切断時に `ReleaseAllAsync` で全仮想デバイスを確実に解放）。

---

## 4. 映像・音声・入力パイプラインの要点

- **映像**: `ddagrab`（等倍＋NVIDIA GPU 時は D3D11 ゼロコピー、縮小時は NV12 転送で PCIe 負荷削減）→ NVENC / AMF / QSV / CPU（**AV1 [IVF] / HEVC / H.264 [FLV]** の即時フレーム送出、`av1_nvenc` / `hevc_nvenc` は自動プローブ＋フォールバック）。回線状況に応じた自動ビットレート調整（`AdaptiveVideoRate`）にも対応。Android 側は `MediaCodec` の低遅延設定（`KEY_LOW_LATENCY` / `KEY_PRIORITY=0` / `KEY_OPERATING_RATE`、Qualcomm `c2.qti.av1.decoder.low_latency` 等を優先）と専用投入スレッド（有界キュー・再利用バッファプール・世代番号付き欠損復帰）により、受信スレッドをデコード待ちから切り離しつつ遅延と GC スパイクを抑制。既定（`MAX_REFRESH_RATE=1`）では 60/90 FPS 配信時も端末最大リフレッシュレート（例: 144 Hz）を維持し、`SurfaceFlinger` の VSync 待ちを短縮する。
- **Wi-Fi メディア転送（UDP 47992）** は映像フレームを 1280B シャードに分割し、8:1 インターリーブ XOR FEC とマイクロペーシングを適用する。Opus 音声（5 ms / 10 ms）および 5 ms 非圧縮 PCM（`udppcm`, 960 B/パケット）も UDP で送る。UDP が未確立の場合や UDP 送信に失敗した場合は TLS/TCP にフォールバックし、USB-C 直接接続では全通信が TLS/TCP を通る。
  - ホストは大きな映像データの UDP 送信をバーストで区切り、音声は WASAPI キャプチャコールバックからスレッドセーフな `UdpMediaSession.TrySendAudioPacket` へ直接送出してバースト間の待ちを最小化する。Android は映像シャードと FEC 復元結果を再利用可能な連続バッファで組み立てる。音声はパケットの重複確認後、映像組み立て用ロックの外で処理する。音声のシーケンス番号に欠番があるときは、到着済みの後続パケットを短時間保留して順序を整える。
  - `MediaCodec` の入力枠を取得できない場合、Android は投入キューに入った時刻を基準に定めた期限と再試行回数の範囲で待つ。期限内に投入できない場合や映像の欠落を検出した場合は、キーフレーム要求を送って復帰を試みる。直接 NVENC で配信中の Windows ホストは、この要求をサブフレームヘルパーへ伝えてキーフレームを生成する。
- **UDP×2** では、同時接続対応の Android 上で通常 Wi-Fi を主回線にし、`SecondaryWifiLink` が PC ホットスポットへのローカル接続を要求する。ホットスポットへの接続試行後に Wi-Fi 低遅延ロックを取得し、配信を開始する。TLS/TCP は主回線を使い、ホストは映像シャード、FEC パリティ、音声（Opus / 5 ms PCM）の同じ暗号化データグラムを両方の UDP 経路へ送る。Android 側は両経路から先着した有効なコピーを処理し、同じカウンターのパケットを重複排除する。副回線を確立できない場合や失った場合は主回線で配信する。ホットスポット単体接続では、ホットスポット側のネットワークを TLS/TCP と UDP の両方に使う。
- **NVENC サブフレーム転送** は試験設定を有効にしたセッションで、NVIDIA GPU 側の DXGI Desktop Duplication と NVENC のサブフレーム読み出しを使う（**H.264 / HEVC / AV1** 対応）。DXGI のハードウェアカーソル情報（`COLOR` / `MASKED_COLOR` / `MONOCHROME`）も D3D11 ピクセルシェーダーでフレームへ合成する。ホストは H.264 / HEVC を 4 スライス、AV1 を 1×4 タイルで圧縮し、読み出せた分から転送する。イベント駆動キャプチャ（`--event-capture`）時は周期の 85% ガード後に `AcquireNextFrame(16)` で画面更新を待機し、描画完了からの位相ズレを抑える。UDP は読み出しごとに既存のシャードと FEC 処理を適用し、UDP×2 では両回線へ送る。Android はピクチャ ID と断片番号で完全なピクチャ（Annex B または AV1 OBU 列）に復元してから投入キュー経由で `MediaCodec` に渡す。欠けたピクチャは破棄して次のキーフレームを待つ。対応するヘルパーを起動できない場合や、セキュアデスクトップでは FFmpeg のフレーム転送を使う。
- **音声** は WASAPI Loopback（イベント同期・MMCSS `Pro Audio`・5 ms バッファ、非対応時は既定ループバックへフォールバック）で 48 kHz ステレオを取り込み、既定で `Concentus` により Opus 5 ms（128 kbps、旧ホスト／旧クライアントは 10 ms 互換）へ圧縮する。Opus オフ時は `PcmAudioFramer` で 5 ms（960 B）にスライスし、`udppcm` 合意時は UDP / UDP×2 で直接送出する。Android 側は既定でネイティブ JNI (`libpocketfit_aaudio.so`, `android-client/src/main/cpp/aaudio_output.c`, `zig cc` ビルド) による **AAudio 低遅延コールバック出力**（`PERFORMANCE_MODE_LOW_LATENCY`・`SHARING_MODE_EXCLUSIVE` 要求・2×バーストハードウェアバッファ・ロックフリー SPSC リング・ルート変更時自動再接続）を優先し、非対応環境では `AudioTrack`（`PERFORMANCE_MODE_LOW_LATENCY`）へ自動フォールバックする。どちらもネイティブ 48 kHz 固定で駆動し、インプロセス線形補間リサンプル（+0.8% / +2.0%）で総滞留を目標値へ収束させつつ、タイムスタンプから推定 HAL 出力遅延を計測してライブ統計と配信ログへ出力する。PC 側で無音デバイスへの一時切替を使った場合、終了時に Windows の既定出力をコンソール・マルチメディア・通信のロールごとに復元する。
- **入力**:
  - `InputTransport` は USB-C 直接接続と明示的な **LAN (Wi-Fi)** 設定で配信経由の入力を優先する。Bluetooth モードでは接続済みの RFCOMM／HID を優先し、未接続時はユーザーが許可したセッションに限り配信経由へ切り替える。
  - `BluetoothController` は RFCOMM の切断後、再接続処理中にアダプターがまだオフなら再試行する。ユーザーが切断した場合や LAN 入力を選んだ場合は、アプリ復帰・配信開始時の自動再接続を抑止する。
  - `ControlQueue` はゲームパッドのボタン・十字キー遷移に加え、`LT` / `RT` トリガーの段階しきい値（`>0` / `>=30` / `>=128`）遷移も順に送信し、遷移間のアナログ連続値を最新状態へ統合する。
  - `START + SELECT` は両ボタンが押された時点でマウス ⇄ ゲームパッドを切り替える。個別押下の送信を待つ猶予は既定 45 ms、調整範囲は 0〜150 ms。
  - 配信経路は `Wire` の単一バッファ送信（5B ヘッダ＋ペイロード）で TLS レコード数を最小化。

配信開始時に Android の `RemotePrefs` と Windows の `ServiceSettings` を読み込み、再試行、並び替え、UDP 送信、ABR、VIIPER の設定を適用する。サービスモードの Windows 設定は `%ProgramData%\PocketFitRemote\service-settings.json` に保存する。Android のライブ統計と配信ログにはデコーダー再試行・キーフレーム要求・音声欠番待ちのカウンターを記録する。[設定値と診断ログの見方](USER_GUIDE.md#詳細調整)

---

## 5. プロトコル仕様・主要モジュール対応表（Windows v1.3.22 / Android v0.36）

Windows ホストと Android クライアント間の通信仕様です。

### 主要モジュール構成
- **Android (`android-client/src/main/java/io/pocketfit/remote/`)**:
  - 画面・UI 制御: `MainActivity`（ライフサイクル・オーケストレーション）、`HomeScreenController`（レスポンシブ 2 カラムホーム画面）、`ControllerOnlyOverlay`（映像なし入力専用画面）、`PlaybackOverlayController`（映像表示・HUD・右上モードバッジ・トースト）、`BluetoothController`（RFCOMM/HID 接続・権限管理）、`MouseMappingDialog` / `SettingsDialogs`（画質・詳細調整・接続詳細/BT 分離ダイアログ） / `UiKit` / `RemotePrefs`、`VirtualKeyboardOverlay`
  - 入力処理: `PadInput`（コントローラー入力・マウスエミュレーション）、`MouseMapping`（十字・WASD 1・WASD 2 の通常／RT 長押しと WASD の LT 長押しの割り当て）、`InputTransport`（Stream/RFCOMM/HID 経路統合）、`TouchInput`、`ControllerMenuNavigation`、`HapticFeedback`、`HidService`、`RfcommClient`
  - 配信メディア: `StreamClient`、`StreamMedia`、`StreamStats`、`StreamAudio`、`NativeAudioOutput` (`aaudio_output.c`)、`UdpMediaReceiver`、`SecondaryWifiLink`、`HostDiscovery`、`SessionLogStore`、`Wire`、`ControlQueue`、`DeviceKeys`
- **Windows ホスト (`windows-host/`)**:
  - 配信・入力コア: `HostRuntime`、`HostState` + `PeerThrottleTable`、`RemoteSession`、`InputRouter`、`RfcommHost`、`WindowsInput`、`ViiperGamepad` + `HidKeyMapper`、`VirtualGamepad`、`AudioRouting`、`OpusAudioEncoder`
  - 映像・転送: `VideoCapture` + `VideoStreamDemuxer`、`DxgiDisplay`、`AdaptiveVideoRate`、`UdpMediaSession`、`DesktopProcess`、`StreamHelpers`、`Wire`
  - サービス・IPC・セキュリティ: `ServiceProtocol`（DTO/定数）、`ServiceIpc`（Server/Client・パイプ ACL）、`CallerIdentity`（トークン/PID/実行ファイル検査）、`WindowsServiceHost`、`ServiceInstaller`、`HostStorage`、`TrustedDevices`、`FirewallSetup`、`UsbAdbBridge`
- **Windows トレイ (`windows-tray/`)**:
  - `Program`、`ServiceWorker`、`HostForm`（`.cs` / `.Settings.cs` / `.Hosting.cs` / `.Status.cs`：上部ステータスヘッダー・承認バナー＋4 タブ構成）、`MobileHotspot`、`UiBuilder`（カード・バッジ・フラットボタンヘルパー）、`TrayDialogs`、`EncoderPresentation`、`BinaryUpdateWatcher`、`TrayHelpers`、`TraySettings`、`FfmpegSetup`、`ViiperSetup`

### ポートとファイアウォール境界
| ポート | 用途 | 暗号化・認証 |
| --- | --- | --- |
| TCP `47990` | 認証・制御・入力・振動・ホットスポット情報同期・USB 配信・UDP フォールバック・旧ホスト PCM 音声 | TLS 1.2/1.3 + ECDSA P-256 |
| UDP `47991` | LAN 自動検出（`PFR-DISCOVER2` / `PFR-HOST2`、旧版は末尾 `1`） | プライベート IP 制限 |
| UDP `47992` | Wi-Fi 低遅延メディア転送（映像シャードと XOR FEC、Opus 5 ms / 10 ms または 5 ms 非圧縮 PCM 音声） | セッション鍵 AES-256-GCM、カウンターによるリプレイ保護 |

`PFR-HOST2` はホスト名・IPv4・ポート・証明書指紋に加え、ホットスポット状態を返す。状態は `off`、`self:<SSID>`（ホットスポット側から探索した場合）、または `on:<IPv4>:<SSID>`。

### `Wire` パケット種別（`windows-host/Wire.cs` ↔ `android-client/.../Wire.java`）
- `Hello (1)` / `Ready (2)` / `Error (3)` / `Video (4)` / `Audio (5)` / `Pointer (6)` / `Ping (7)` / `Pong (8)` / `Gamepad (9)` / `Challenge (10)` / `Proof (11)` / `PairingRequired (12)` / `Paired (13)` / `Keyboard (14)` / `NetworkFeedback (15)` / `VideoRate (16)` / `Rumble (17)`（2B、`[left, right]`） / `KeyframeRequest (18)`（0B） / `HotspotConfig (19)`
- **RFCOMM 入力プロトコル**: `PFR-RFCOMM4` は `Pong` の 1 バイトで仮想 Xbox パッドの準備状態（`0` または `1`）を通知します。旧ホストには `PFR-RFCOMM3`（`Rumble` 対応）、`PFR-RFCOMM2`、`PFR-RFCOMM1` の順で接続します。

### `PFR2` ハンドシェイク拡張と `READY` 応答
- **クライアント要求（機能トークン、`+` 区切り）**: `av1` / `hevc` / `h264`、`abr`、`opus`、`opus5`、`udppcm`、`udp`、`dualudp`、`rumble`、`subframe`（旧ホストが拒否した場合は新音声トークンから順に落として互換モードで再接続）。
- **ホスト応答（`READY`）**:
  - 0〜6 行目: `width`, `height`, `audioRate`, `channels`, `fps`, `monitorCount`, `activeMonitor`
  - 7 行目: 確定コーデック（`av1` / `hevc` / `h264`）
  - 8 行目: `+` 区切りの有効機能（`abr`、`opus`、`opus5`、`udppcm`、`rumble`、`subframe`、`udp=<port>:<sessionIdHex8B>:<keyBase64Url_32B>`、`altudp=<ホットスポット IPv4>`）

`subframe` を双方が指定した場合、映像ペイロード（H.264 / HEVC / AV1）は従来の完全ピクチャまたは 7 バイトのヘッダー付き断片になる。最初のバイト `0xff` は断片の識別子（Annex B の先頭 `0x00`・AV1 OBU の先頭 `0x00..0x7E` のいずれとも衝突しない）、2 バイト目は開始・終了・キーフレームのビット、3 バイト目は 0 始まりの断片番号、残りの 4 バイトはピクチャ ID（ビッグエンディアン）。TCP の `Video` と UDP の映像シャードは同じペイロード形式を使う。

### ホットスポット接続情報の同期

クライアントは配信とは別の TLS 接続で `PFR2\n<端末名>\nHSYNC\n-\n<端末公開鍵>` を `Hello` として送る。ホストは `Challenge` / `Proof` で端末鍵を確認し、登録済みの端末に `HotspotConfig`（UTF-8 の `SSID\nパスワード`）を返す。Android は保存情報が足りないときのほか、保存済み情報でホットスポットに接続できなかったときにも同期し、変更があれば再試行する。

### UDP `47992` パケット構造（`UdpMediaSession.cs` ↔ `UdpMediaReceiver.java`）
- **外側フレーム**: `[0..7] sessionId (8B)` + `[8..15] nonceCounter (uint64 BE)` + `AES-256-GCM 暗号文` + `GCM Tag (16B)`
  - AAD = 先頭 16B、Nonce (12B) = `sessionId[0..3]` + `nonceCounter (8B BE)`
  - カウンターの領域はホスト送信が最上位ビット `0`、クライアントの主回線が上位 2 ビット `10`、副回線が `11`。ホストはクライアントの経路ごとに最大カウンターを保持し、Android は両受信経路で共通のスライディングウィンドウを使う。
- **平文種別**:
  - `1 (KindHello)`: 1B（クライアント → ホストの到達確認と 2 秒ごとのキープアライブ）。主回線の送信元 IP は TLS ピアと一致し、副回線はホットスポットのサブネットに属する必要がある。副回線から 6 秒超受信がなければ、ホストはその送信先を外す。
  - `2 (KindAudio)`: `[0]=2`, `[1..4]=audioSeq (uint32 BE)`, `[5..]=Opus パケット (5 ms / 10 ms, 128 kbps) または非圧縮 5 ms ステレオ PCM (960 B)`。受信側は既に処理したシーケンス以前の音声を破棄する。
  - `3 (KindVideoData)`: `[0]=3`, `[1..4]=frameId`, `[5..6]=shardIdx`, `[7..8]=totalShards`, `[9..10]=fecGroupSize (8)`, `[11..14]=frameTotalLen`, `[15..]=データ (最大 1280B)`
  - `4 (KindVideoFec)`: `[0]=4`, `[1..4]=frameId`, `[5..6]=groupIdx`, `[7..8]=totalShards`, `[9..10]=fecGroupSize (8)`, `[11..14]=frameTotalLen`, `[15..]=1280B インターリーブ XOR パリティ`（シャード `s % numGroups == groupIdx` をカバーし、連続 `numGroups` パケットまでの Wi-Fi バースト欠損を即時復元）

### エンコーダー自動検出と負荷の目安（Windows トレイ UI にも表示）
- **GPU ベンダー自動フィルタ**: `DxgiDisplay.DetectAvailableEncoders()` が DXGI のハードウェアアダプター（ソフトウェアアダプター除外）の `VendorId`（NVIDIA `0x10DE` / AMD `0x1002` / Intel `0x8086`）を検出し、非搭載 GPU のエンコーダーは `HostForm` の選択肢から除外、既定値と `ServiceWorker.SanitizeSettings()` も搭載 GPU の最善候補へ自動調整する。
- **負荷が高い順**: `CPU (H.264 / libx264)`（CPU 使用率・発熱が最大） ＞ `AMD AMF` / `Intel Quick Sync`（GPU 専用メディアエンジン使用・H.264、別 GPU 構成時はコピー負荷あり） ＞ `NVIDIA NVENC`（GPU 専用エンコード回路＋等倍時ゼロコピーで 3D GPU・CPU 影響最小、**AV1 / HEVC / H.264 全対応**）。
- **NVIDIA 非搭載 PC（AMD / Intel）での動作**: NVENC・AV1/HEVC・D3D11 ゼロコピーのみ無効（Android 側が AV1/HEVC 優先のまま接続しても自動で H.264 にフォールバック）。DXGI `ddagrab`・Opus 10ms 音声圧縮・UDP `47992` (AES-256-GCM + XOR FEC)・Xbox 360 振動・Windows サービス（UAC/ロック画面）はすべて通常どおり利用可能。
