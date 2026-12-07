# Pocket Fit Remote

KONKR Pocket Fit（および一般的な Android 9 以降のスマートフォン／タブレット＋Bluetooth／USB-C コントローラー）から Windows 11 の画面と音声を受け取り、コントローラー、マウス、キーボード、タッチで PC を操作するアプリです。

- [インストール手順](docs/INSTALL.md) — Windows の MSI・EXE、Android の APK、FFmpeg・ADB・仮想入力のセットアップ
- [使い方ガイド](docs/USER_GUIDE.md) — 初回承認、接続の切り替え、ボタン割当、トラブル対応

## 接続方式

| 接続方式 | 映像・音声とタッチ | 物理コントローラーの入力・振動 |
| --- | --- | --- |
| USB-C 直接接続 | USB デバッグの `adb reverse`（TCP 47990） | 同じ USB 接続でゲームパッド・マウス・キーボード入力と Xbox 360 振動を双方向送信 |
| 家庭内 LAN、Windows のモバイルホットスポット、USB テザリング | 制御は TLS/TCP 47990、メディアは暗号化 UDP 47992（AES-256-GCM + XOR FEC、ブロック時は自動で TCP フォールバック）。LAN の自動検出は UDP 47991 | 接続済みの Bluetooth RFCOMM（振動フィードバック対応）または HID を優先。未接続時は確認後に配信先 PC へ送信 |
| 映像なしで PC 操作 | Android の入力専用画面を使用 | Bluetooth RFCOMM（振動フィードバック対応）または HID |

初回の配信接続は両端に表示される 4 桁の確認コードを照合して Windows 側で承認します。登録済みの端末は同じホストに承認なしで再接続できます。Windows サービスモード（`PocketFitRemoteService`、`LocalSystem`）を有効にすると、**UAC 確認画面や Windows ロック画面（サインイン画面）も切断せずに Pocket Fit へ映してそのまま操作**できます。Windows ファイアウォールの受信規則はプライベートネットワークの同一サブネットに限定され、ロック画面中の配信接続は登録済み端末に限られます。RFCOMM の接続許可は Windows の Bluetooth ペアリングで管理します。Windows ホスト経由で XInput を使う場合は VIIPER と usbip-win2 を用意します。

画質は 720p／1080p／1440p、30／60／90／120 fps、10〜50 Mbps から選べます。映像コーデックは **AV1 / HEVC（H.265）/ H.264** に対応し、Windows の NVIDIA NVENC と Pocket Fit のハードウェアデコーダーに応じて自動選択・フォールバック（AV1 → HEVC → H.264）します。自動ビットレートを有効にすると、回線が混雑したときに映像のビットレートを下げ、安定したら設定した上限まで徐々に戻します。 [画質設定の手順](docs/USER_GUIDE.md#配信の画質を設定する)

映像の取り込みは DXGI Desktop Duplication（`ddagrab`）を優先し、条件に応じて `gdigrab` に切り替えます。NVIDIA GPU で DXGI キャプチャが使え、2560×1440 の画面を 1440p で配信すると、縮小なしで映像を GPU 上のままエンコーダーに渡せます。配信するモニターを選べます。音声は WASAPI 48 kHz ステレオを取り込み、既定で **Opus 低遅延 10 ms（128 kbps、非圧縮 PCM 比で約 92% 帯域削減）** に圧縮して配信します（非圧縮 PCM への切替も可）。Pocket Fit 側の再生開始バッファは 20〜120 ms に設定できます。ゲームパッドモードでは **入力設定** から Xbox 360 振動（ランブル）をオンにすると、Pocket Fit のバイブレーションへフィードバックできます（既定オフ）。

マウスモードは **十字・WASD 1・WASD 2** から選べます。どちらの WASD プリセットでも、左スティックは常に **W A S D**、右スティックは通常カーソル移動で、`RT` レイヤーでは上下スクロールになります。WASD では `RT` と `LT` が固定のレイヤーキーです。トリガー同士の組み合わせは割り当て可能で、初期設定では `LT` を先に押してから `RT` で Shift、`RT` を先に押してから `LT` で Q を入力します。マウス ⇄ コントローラーの切り替えは **START と SELECT の同時長押し（約 0.55 秒、同時押し猶予 0〜300 ms 調整可）**、十字 ⇄ 最後に選んだ WASD プリセットの切り替えは **`RT + RB`** です。配信中は右上に現在のモードとレイヤーを表示し、配信メニューから半透明の JIS オンスクリーンキーボードを開けます。 [ボタン割当・操作一覧](docs/USER_GUIDE.md#マウスモードの初期マッピング一覧)

## 開発用の起動

Windows の EXE・MSI と Android の APK を生成するコマンドは [ソースからビルド](docs/INSTALL.md#ソースからビルド) を参照してください。

Windows のコンソールホストは .NET 10 SDK があればリポジトリのルートから起動できます。

```powershell
dotnet run --project windows-host -- --help
dotnet run --project windows-host -- 192.168.0.10 'C:\ffmpeg\bin\ffmpeg.exe' nvenc --rfcomm
dotnet run --project windows-host -- --rfcomm
```

`192.168.0.10` は PC の対象インターフェースの IPv4 に置き換えます。対応エンコーダーは `nvenc`、`amf`、`qsv`、`cpu` です。コンソールで `a` を入力して承認、`d` で切断、`p` で PIN を再発行、`q` で終了します。

## 開発資料

- [アーキテクチャ・セキュリティ設計](docs/ARCHITECTURE.md)
- [初期設計書](docs/INITIAL_DESIGN.md)

## ライセンス

自作コードは [MIT License](LICENSE) で公開しています。Windows 配布物に含まれる依存ライブラリおよび別途セットアップ時に取得する外部ツールのライセンスは [THIRD_PARTY_NOTICES.md](THIRD_PARTY_NOTICES.md) を参照してください。
