# 入力（Windows 受信側）アーキテクチャ

Pocket Fit から届いた入力を、Windows 上のゲームパッド・マウス・キーボードの入力に変えるまでの構成です。判断の背景は [DESIGN.md](DESIGN.md)、パケットの仕様は [protocol](../../protocol/ARCHITECTURE.md)、送信側は [input/android](../android/ARCHITECTURE.md) を参照してください。

## 1. 入力の経路

```mermaid
flowchart LR
  subgraph PF[Pocket Fit]
    PAD[PadInput]
  end
  subgraph W[Windows ホスト]
    RF[RfcommHost]
    RS[RemoteSession\n配信経路]
    IR[InputRouter]
    VG[VirtualGamepad\nSharedVirtualGamepad]
    VP[ViiperGamepad\nviiper.exe]
    WI[WindowsInput\nSendInput]
  end
  PAD -->|Bluetooth RFCOMM| RF
  PAD -->|TLS/TCP 47990| RS
  PAD -->|UDP 47992 絶対ポインタ| RS
  RF --> IR
  RS --> IR
  RS -->|絶対ポインタ| WI
  IR --> VG --> VP
  IR --> WI
```

- **Bluetooth RFCOMM**: `RfcommHost` が受信します。`PFR-RFCOMM1` / `2` / `3` / `4` を使い分けます。ソケットに認証・暗号化を要求し（未ペアリング時は接続時にボンド）、`LocalAddress` を配信の `READY`（`btaddr=`）で通知します。`READY` 後の返信（`Pong` / `Rumble`）は `RfcommResponses` が単一ライター（容量 16 チャネル＋`latestRumble` コアレス）で送信します。
- **配信経路**: 配信の TLS/TCP（`47990`）上で、`Gamepad (9)`、`Pointer (6)`、`Keyboard (14)` を受信します。USB-C 接続のとき、またはユーザーが許可した／LAN 入力優先のときに使います。絶対ポインタ（`Pointer` mode 0/1）は UDP `47992`（`KindInput = 5`、`RemoteSession.DispatchUdpInput`）でも受信し、ロック画面判定を通した上で `WindowsInput` へ渡します。
- **Bluetooth HID**: Android が標準の HID デバイスとして振る舞うため、Windows の標準機能が処理し、ホストアプリは介在しません。
- **ルーティング**: `InputRouter` が、VIIPER が使えるときは VIIPER の仮想 USB デバイスへ、使えないときは `WindowsInput`（`SendInput`）へ振り分けます。

## 2. 仮想入力（VIIPER + usbip-win2）

- **構成**: Windows ホストが、公式の `viiper.exe` を別プロセスとして起動します。MIT ライセンスの `Viiper.Client`（0.9.0）を通して、同一の仮想 USB バス上に、**Xbox 360（XInput）/ USB マウス / USB キーボード** を生成します。署名済みのカーネル USB ドライバ（`usbip-win2` 0.9.8.1）を経由するため、ゲームの画面や UAC の画面でも入力が通ります。
- **バックエンドの優先順位**: VIIPER + `usbip-win2` → ViGEmBus → マウス／キーボードのみ。
- **非公開の起動**: `viiper.exe` は、必ず次の引数で起動し、LAN には一切ポートを開きません。
  - `--usb.addr=127.0.0.1:<空きポート>`、`--api.addr=127.0.0.1:<空きポート>`
  - `--api.require-local-host-auth`（`%APPDATA%\VIIPER\viiper.key.txt` のパスワードで認証）
  - `--no-tray`、`--update-notify=none`、`--log.level=warn`
  - `--api.auto-attach-local-client --api.auto-attach-windows-native`（`usbip.exe` を使わず、`usbip-win2` へネイティブの IOCTL で接続）
  - `--usb.write-batch-flush-interval=0`（即時フラッシュ）
  - 接続のタイムアウトは `--api.device-handler-connect-timeout=30s`、`--connection-timeout=30s` です。
- **バイナリの検証**: `ViiperSetup` が、公式の `viiper-windows-amd64.exe`（v0.9.0）を取得するとき、固定の SHA-256 と照合します。一致しないときは、配置せずに破棄します。
- **ライセンスの分離**: `PocketFit.Host` がリンクする `Viiper.Client` は MIT です。GPL-3.0 の `viiper.exe` は、無改造の別プロセスとして起動するため、自作のアプリ側に GPL は及びません。

## 3. ライフサイクル

- **起動**: RFCOMM のクライアントが接続したとき、または配信経路で入力を受けたときに、`SharedVirtualGamepad.Acquire()`（内部で `VirtualGamepadFactory.TryCreate` → `ViiperGamepad.StartInBackground`）で仮想ゲームパッドを初期化します。USB-C の接続では、`eagerVirtualInput` により接続直後に VIIPER を起動して、すぐにゲームをプレイできるようにします。
- **共有**: `SharedVirtualGamepad` は、参照カウントと 1.5 秒の猶予タイマーで、`RfcommHost` と `RemoteSession` が単一の仮想 USB バスを共有します。モニター切替の再接続でも、デバイスを維持します。
- **終了時の後処理（`DisposeAsync`）**:
  1. ニュートラル状態（全ボタン解放、スティック中央）を送って、押しっぱなしを防ぎます。
  2. `ViiperDevice` を切断し、`BusRemoveAsync` を呼んで、`ViiperClient` を破棄します。
  3. 管理している `viiper.exe` の子プロセスを、確実に終了します。
- **途絶時の自動解放**: Xbox 360 のゲームパッドは、750 ms 以上の無通信でニュートラルを送ります。USB マウス・キーボードの長押しは、定期の Ping では解放せず、セッションの切断時に `ReleaseAllAsync` で、すべての仮想デバイスを解放します。

## 4. 安定化と自動復旧

- Xbox 360 の振動出力（2B）と、キーボード LED の出力（1B）を、`OnOutput` で常時ドレインします。左右のモーターの強度は、配信経路または Bluetooth RFCOMM（`PFR-RFCOMM3` 以降）を通じて、Pocket Fit のバイブレーションに反映します。
- `ViiperGamepad` は、送信が完了した時点を起点に、Xbox 360 のボタンと `LT` / `RT` トリガー（しきい値 30 以上）の押下を、設定した時間（`min_button_hold_ms`、範囲 0〜100 ms・既定 20 ms；解放遅延の `viiper_defer_release` は既定有効、`POCKETFIT_VIIPER_DEFER_RELEASE=0` で無効化可、`GamepadTiming` として渡す）だけ保ちます。同じ入力を再び押す前には、解放の状態を最低 8 ms 保ちます。USB キーボード・マウスボタンにも、最小保持（12 ms / 解放 8 ms）を適用し、Wi-Fi TCP のバーストで上書きされて抜けるのを防ぎます。時間の計測には単調時計を使い、短い待機には、Windows の高精度タイマー（`HighResolutionTimer`）を使います。`InputRouter` はゲームパッドのディスパッチ回数・平均/最大処理時間（`TimingSummary`）を計測してセッション終了時にログ出力します。
- `OnDisconnect` や送信失敗のときは、ログを記録して、壊れたデバイスを破棄し、`xbox360` を自動で再アタッチします。サーバーが不調のときは、`SharedVirtualGamepad` が透過的に再起動します。

## 5. SendInput（フォールバック）

- Win32 の `INPUT` 構造体は、x64 で 40 バイトの共用体（`[StructLayout(LayoutKind.Explicit)]`）として定義し、`MouseInput` と `KeyboardInput` を offset 0 で共有します。
- 矢印キー、`Home` / `End` / `PageUp` / `PageDown` / `Delete` / `Insert`、右側の修飾キーなどには、`KEYEVENTF_EXTENDEDKEY (0x0001)` を付けます。あわせて、`MapVirtualKeyW(vk, MAPVK_VK_TO_VSC)` でスキャンコードも設定します。
- キーボードは、前回の押下集合との差分から、`KEYDOWN` / `KEYUP` を発行します。ショートカットは、修飾キーを先に DOWN し、解放するときは、通常のキーを先に UP します。
- `Release()` が、マウスの 5 ボタンすべてと、保持中のすべてのキーへ `KEYUP` を送ります。
- セキュアデスクトップ（UAC・ロック画面）では、専用スレッドが `OpenInputDesktop` と `SetThreadDesktop` で入力デスクトップに追従してから、`SendInput` を呼びます。VIIPER はカーネルドライバ経由なので、`Winlogon` でもそのまま動きます。

## 6. セットアップ（別の PC へ移すとき）

1. `usbip-win2` の署名済みインストーラー（`USBip-0.9.8.1-x64.exe`）を、一度だけ実行して、ドライバを導入します。
2. `PocketFitRemote` の設定画面にある **「VIIPER取得」** で、`viiper.exe` を取得します（SHA-256 検証付き）。`PocketFitRemote.exe` と同じフォルダーに `viiper.exe` を置く方法もあります。
3. Pocket Fit で **Bluetooth 入力** の **RFCOMM** を選んで接続し、ゲームパッドモードにすると、Windows 上に仮想 Xbox 360（`XInput`）が現れます。

詳しい手順は [INSTALL.md](../../../user/INSTALL.md) を参照してください。

## 7. 主要モジュール

`InputRouter`、`RfcommHost`、`RfcommResponses`、`WindowsInput`、`ViiperGamepad` + `HidKeyMapper`、`VirtualGamepad`（`SharedVirtualGamepad`）、`HighResolutionTimer`、`windows-tray/ViiperSetup`
