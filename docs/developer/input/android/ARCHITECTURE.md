# 入力（Android 送信側）アーキテクチャ

Pocket Fit が、物理ボタン・スティック・タッチを読み取り、PC へ送るまでの構成です。設計判断は [DESIGN.md](DESIGN.md)、パケットの仕様は [protocol](../../protocol/ARCHITECTURE.md)、受信側は [input/windows](../windows/ARCHITECTURE.md) を参照してください。

## 1. 入力の経路

`InputTransport` が、次の 3 つの経路を統合します。

- **配信経路（Stream）**: USB-C 直接接続と、明示的に選んだ **LAN (Wi-Fi)** では、配信の経路で入力を送ります。
- **Bluetooth RFCOMM**: Bluetooth モードで、接続済みのときに優先します。Windows ホストを経由し、振動にも対応します（`RfcommClient`）。
- **Bluetooth HID**: Windows の標準の周辺機器として直接つなぎます（`HidService`）。

Bluetooth モードで、RFCOMM も HID も未接続のときは、ユーザーが許可したセッションに限り、配信の経路へ切り替えます。`BluetoothController` は、RFCOMM が切れた後の再接続の処理中に、アダプターがまだオフなら再試行します。ユーザーが切断したとき、または LAN 入力を選んだときは、アプリへの復帰と配信の開始での自動再接続を抑止します。

## 2. 入力の処理

- **`PadInput`**: コントローラーの入力を取得し、モードごとに処理します。
  - マウスモードでは、125 Hz の専用スレッドで、経過時間（`dt`）を積分して、カーソルを動かします。
  - マウスのボタンの割り当てを評価して、マウスのボタン、速度、スクロール、キーを合成します（[DESIGN.md](DESIGN.md) を参照）。
  - `START + SELECT` は、両方が押された時点で、マウス ⇄ ゲームパッドを切り替えます。個別の押下を送るまでの猶予は、既定で 45 ms、調整できる範囲は 0〜150 ms です。
- **`MouseMapping`**: 割り当ての定義です。十字・WASD 1・WASD 2 のプリセットと、通常／RT 長押し（WASD では LT 長押しも）の割り当てを持ちます。
- **`ControlQueue`**: ゲームパッドのボタン・十字キーの遷移と、`LT` / `RT` トリガーの段階しきい値（`>0` / `>=30` / `>=128`）の遷移を、順に送ります。遷移の間のアナログの連続値は、最新の状態にまとめます。
- **`TouchInput`**: タッチを、映像の表示領域から PC 画面の座標へ変換して送ります。
- **`HapticFeedback`**: ホストの `Rumble (17)` を、`VibratorManager` に反映します（既定はオフで、入力設定で切り替えます）。
- **`ControllerMenuNavigation`**: 未配信のときに、コントローラーで UI を操作します。

## 3. Bluetooth HID

`HidService.java` の複合ディスクリプタです。

| Report ID | 内容 | サイズ |
| --- | --- | --- |
| `1` | ゲームパッド | 9 バイト |
| `2` | マウス（5 ボタン） | 4 バイト: `[buttons (5bit + pad 3bit), X, Y, Wheel]` |
| `3` | キーボード（標準の 6KRO） | 8 バイト: `[modifierMask, 0x00, usage1..usage6]` |

- SDP のサブクラスは、`SUBCLASS1_COMBO | SUBCLASS2_GAMEPAD` です。
- `onGetReport` は、キーボード（`id == 3`）の問い合わせに、現在の 8 バイトを返します。`release()` は、Report ID 1 / 2 / 3 のすべてに、ニュートラルのレポートを送ります。
- **注意**: Windows は、Bluetooth のペアリング時に、SDP と HID ディスクリプタをキャッシュします。ディスクリプタが変わった（5 ボタンのマウスとキーボードを追加した）後は、Bluetooth HID の直接接続を使う場合に限り、一度だけ Windows 側のデバイスを削除して、再ペアリングする必要があります。RFCOMM だけを使う場合は、再ペアリングは要りません。

## 4. RFCOMM クライアント

`RfcommClient.java` は、`PFR-RFCOMM3` で接続し、旧ホストには `PFR-RFCOMM2`、`PFR-RFCOMM1` の順でフォールバックします。マウスの相対移動は、ボタンの遷移を保ったまま、まとめて送ります（コアレス）。送信後に、すぐ `flush()` します。

## 5. UI

- **マウスボタンの割り当て**: 配信前の設定画面から開き、配信中の HUD からも即座に変更できます（`MouseMappingDialog`）。
  - 一覧のダイアログで、全物理ボタンを表示し、「初期設定に戻す」と「閉じる」を備えます。
  - 行をタップすると、アクション選択のダイアログが開き、カテゴリ（マウス操作、基本キー、ショートカット、英字、数字・ファンクション、なし）から選べます。選んだ時点で、保存して反映します（`pad.configure(settings)`）。
- **配信中の表示**: 操作バーは数秒後に自動で隠れ、画面の上端に小さなハンドルだけが残ります。モードを切り替えたときは、トーストで表示します。統計は任意で、左上に小さく表示します（既定はオフ）。

## 6. 主要モジュール

`PadInput`、`MouseMapping`、`InputTransport`、`TouchInput`、`ControllerMenuNavigation`、`HapticFeedback`、`HidService`、`RfcommClient`、`BluetoothController`、`ControlQueue`、`MouseMappingDialog`、`VirtualKeyboardOverlay`、`ControllerOnlyOverlay`（映像なしの入力専用画面）
