# 入力（Android 送信側）設計

マウスモードとボタン割り当ての設計判断を記します。構成の説明は [ARCHITECTURE.md](ARCHITECTURE.md) を参照してください。

## 1. 目的

マウスモード中の各物理ボタンに、マウスのボタン、速度の調整、スクロール、単体のキー、ショートカットを、自由に割り当てられるようにします。

- ゲームパッドモードには影響せず、従来どおり標準のコントローラーとして動作します。
- **RFCOMM（Windows ホスト経由）** と **Bluetooth HID（直接接続）** の両方で、同じ割り当て設定が、そのまま動くようにします。
- モード切替、切断、フォーカス喪失のときは、押下中のマウスボタンとキーを、すべて確実に解除します。

## 2. 割り当て対象の物理ボタン（16 入力）

`START` と `SELECT` を同時に押すと（既定の猶予は 45 ms）、モードが切り替わります。ゲームパッドモードでは、各ボタンの単独の長押しを、通常の入力として送ります。

| ID | 物理ボタン | 既定の割り当て（十字プロファイル通常 / RT レイヤー） |
| --- | --- | --- |
| `A` | A（A↔B・X↔Y 入れ替え時は論理 A） | マウス: 左クリック |
| `B` | B（入れ替え時は論理 B） | キー: `Esc` |
| `X` | X（入れ替え時は論理 X） | キー: `Enter` |
| `Y` | Y（入れ替え時は論理 Y） | キー: `Tab` |
| `LB` | LB（`L1`） | マウス: 左クリック |
| `RB` | RB（`R1`） | マウス: 右クリック / RT レイヤー: マウスモード切替（十字 ⇄ WASD、`ui:toggle_dpad`） |
| `LT` | LT（`L2`、左トリガー） | `Alt + Tab`（長押しで `Alt` 保持、`KEY_TAP_HOLD_MOD`） |
| `RT` | RT（`R2`、右トリガー） | マウス: 速度アップ（押している間）＋ RT レイヤー |
| `L3` | 左スティックの押し込み | オンスクリーンキーボード表示 / 閉じる（`ui:keyboard`） |
| `R3` | 右スティックの押し込み | `Win + Shift`（0.25 秒以上長押しで保持、`KEY_HOLD_MOD`） |
| `DPAD_UP` / `DOWN` / `LEFT` / `RIGHT` | 十字キー | キー: `↑` / `↓` / `←` / `→` |
| `START` | START | マウス: 中クリック / RT レイヤー: 配信・操作画面を終了（`ui:exit`） |
| `SELECT` | SELECT | `Win + Shift + S`（スクリーンショット） |

トリガー（`LT` / `RT`）に「速度アップ／ダウン」を割り当てたときは、アナログの引き具合に応じて、滑らかに加減速します（最大約 2.25 倍、最小約 0.3 倍）。クリックやキーを割り当てたときは、しきい値（押下 0.45 以上で ON、0.25 未満で OFF のヒステリシス）で、デジタル入力として扱います。

実際の初期値や、WASD のプリセットは、[USER_GUIDE](../../../user/USER_GUIDE.md#マウスモードの初期マッピング一覧) を参照してください。

## 3. 割り当てられるアクション

- **マウス操作**: なし（未割当）、左／右／中クリック、戻る（`X1`）／進む（`X2`）、速度アップ／ダウン（押している間）、スクロール上／下（長押しのリピートに対応）、UI 操作 3 種（`ui:keyboard`: キーボード表示／閉じる、`ui:toggle_dpad`: マウスモード切替［十字 ⇄ WASD］、`ui:exit`: 配信・操作画面を終了）
- **よく使うキー**: `Enter`、`Esc`、`Space`、`Backspace`、`Tab`、`Delete`、矢印、`PageUp` / `PageDown` / `Home` / `End`、修飾キー単体（`Ctrl` / `Alt` / `Shift` / `Win`）、`Win + Shift`（0.25 秒以上長押しで保持、`KEY_HOLD_MOD`）
- **ショートカット**: `Alt + Tab`（120 ms で `Tab` を離し、`Alt` は離すまで保持、`KEY_TAP_HOLD_MOD`）、`Win + D`、`Ctrl + C` / `V` / `X` / `Z`、`Ctrl + W` / `T`、`Alt + F4`、`Win + Tab`、`Win + Ctrl + O`（スクリーンキーボード）、`Win + Shift + S`（スクリーンショット）
- **英字（A〜Z）・数字・Fキー（0〜9 / F1〜F12）**: `A`〜`Z`、`0`〜`9`、`F1`〜`F12`

## 4. データモデル

- アクションは、**修飾キーのビットマスク（Ctrl / Shift / Alt / Win）+ キーコード** で、統一して表現します。プリセットも単体のキーも、同じ形式なので、後から任意の組み合わせの UI を、データの移行なしで追加できます。
- **`Action` の種類（`Kind`、全 11 種）**: `NONE`、`MOUSE_BUTTON`（mask `1..16`）、`MOUSE_SPEED_UP`、`MOUSE_SPEED_DOWN`、`MOUSE_WHEEL`（`+1` / `-1`）、`KEY`（`modifiers`、`hidUsage`、`windowsVk`）、`KEY_TAP_HOLD_MOD`、`KEY_HOLD_MOD`、`TOGGLE_KEYBOARD`、`EXIT_SESSION`、`TOGGLE_MOUSE_PROFILE`
- **保存形式**: 文字列にシリアライズして、`SharedPreferences("settings")` に `<profilePrefix><layerPrefix><BUTTON_ID>` で保存します。`profilePrefix` は `map_`（十字）/ `map_wasd2_`（WASD 1）/ `map_wasd_`（WASD 2）、`layerPrefix` は `""`（通常）/ `"rt_"`（RT）/ `"lt_"`（LT）です（例: `map_A`、`map_wasd2_rt_RB`）。アクティブなマウスプロファイルは `mouse_profile_wasd` と `mouse_wasd_preset_2` に保存します。値の例: `"none"`、`"mouse:left"`、`"mouse:speed_up"`、`"mouse:wheel_up"`、`"key:0:ENTER"`、`"key:1:C"`、`"key:4:TAB"`、`"ui:exit"`。「初期設定に戻す」で一括して戻せます。
- **キー定義テーブル**: USB HID Usage ID（Page 0x07）と Windows の Virtual-Key（`VK_*`）の対応は、`MouseMapping` 内の静的テーブル（`BY_ID` / `register` / `registerKey`）と `VirtualKeyboardOverlay.LAYOUT` で一元管理します。RFCOMM（Windows VK を送信）と Bluetooth HID（HID Usage ID を送信）の変換のずれを防ぐためです。

## 5. 入力の評価ロジック（`PadInput`）

マウスモード中（`mouse && !touch`）は、キーや軸が変わるたびと、125 Hz のループで、次のように合成します。

1. **現在のプロファイルとレイヤー**を評価します。レイヤーは `Layer.NORMAL` / `Layer.RT` / `Layer.LT`（`LT` は WASD プロファイルのみ）です。WASD プロファイルでは左スティックを `W / A / S / D` キー入力（ヒステリシス 0.35 / 0.25）に変換し、右スティックでカーソル移動します（`RT` 長押し中は右スティックが上下スクロールに切替）。WASD で `LT` を 250 ms 未満で短押し（他ボタンと併用なし）した場合は、通常割り当てを 55 ms パルス送信します。
2. **押下中の物理ボタンの集合**を求め、押下時点のレイヤーで決定したアクションをボタン解放までラッチ（`buttonActions`）して合成します。
   - `mouseButtons`: 5 ビットの OR で合成します（左 / 右 / 中 / 戻る / 進む）。
   - `speedUpAmount` / `speedDownAmount`: LT / RT ではアナログ値（`0..1`）、通常のボタンでは `0` か `1` です。
   - `wheelDirection`: ボタンに割り当てたスクロール上／下です。最初は即座に 1 ノッチ、長押しの間は一定の間隔で連続して回します。
   - `keyModifiers`（OR で合成）と、押下中の `keyList`（最大 6 キー、重複を除去）。`KEY_TAP_HOLD_MOD` は 120 ms でキーを離して修飾のみ保持、`KEY_HOLD_MOD` は 250 ms 以上保持で修飾キーを有効化します。
   - UI アクション（`TOGGLE_KEYBOARD` / `TOGGLE_MOUSE_PROFILE` / `EXIT_SESSION`）はリスナー経由で UI スレッドへ通知します。
3. 前回送った状態と比べて、差分があれば、すぐに送ります（`sendMouse(...)` / `sendKeyboard(modifiers, hidUsages, windowsVks)`）。
4. **ショートカットの押下順序**: たとえば `Ctrl + C` を 1 つのボタンに割り当てたときは、修飾キー（`Ctrl`）を先に DOWN してから `C` を DOWN し、解放では `C` を UP してから `Ctrl` を UP します。`C` だけが誤って入力されるのを防ぐためです。

## 6. マウスの操作感

- **専用の高精度スレッド**: マウスの更新は、UI スレッドの `postDelayed` ではなく、専用の 125 Hz のスレッドで、経過時間（`dt`）を積分します。UI スレッドの遅れによるジッターや、60 Hz 配信、120 / 144 Hz のディスプレイとの周期的なビートによる、カクつきを避けるためです。
- **放射状のデッドゾーンと加速カーブ**: X / Y を別々に計算すると、斜めの移動で軸にスナップして、速度にむらが出ます。そのため、スティックのベクトルに対して、放射状に適用します。
- **送信側のまとめ**: 相対移動をまとめて、送信の詰まりに備えます。ただし、マウスボタンの遷移の順序は、保ちます。Windows 側は、移動量を `[-127, 127]` に分割します。
- **未配信時**: ホームや設定では、コントローラーの入力を PC へ送らず、Android の UI の操作に回します。

## 7. 互換性

- キーボードに対応していない古い Windows ホストでは、キーボードの送信を無効にし、マウスボタンも `0..3` に制限します（エラーによる切断を避けるため）。
- HID のディスクリプタを変えると、Windows のキャッシュの都合で、Bluetooth HID の直接接続に限って、再ペアリングが一度必要です（[ARCHITECTURE.md](ARCHITECTURE.md) を参照）。

## 8. 入力モード間の切り替えで気をつけること

- **モード切替ボタンの消費フラグ**: `ACTION_UP` が欠落すると、`modeChordConsumed` が解除されなくなります。新規の押下、または一定時間（2.5 秒）で、自動的に解除します。
- **ゲームパッドのボタン遷移**: 高速な連打で、ボタンの押下と解放が、1 つの枠で上書きされると、短いタップが消えます。ボタンと十字キーの遷移は、`urgent` キューに保持し、連続値の更新だけを、まとめます。
