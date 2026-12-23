# Pocket Fit Remote

KONKR Pocket Fit（および一般的な Android 9 以降のスマートフォン／タブレット＋Bluetooth／USB-C コントローラー）から Windows 11 の画面と音声を受け取り、コントローラー、マウス、キーボード、タッチで PC を操作するアプリです。

- [インストール手順](docs/user/INSTALL.md) — Windows の MSI・EXE、Android の APK、FFmpeg・ADB・仮想入力のセットアップ
- [使い方ガイド](docs/user/USER_GUIDE.md) — 初回承認、接続の切り替え、ボタン割当、トラブル対応
- [FAQ: 無線2回線](docs/user/FAQ.md) — Wi-Fi 同時接続、WPA 認証、DHCP、UDP×2 と FEC 分離の使い分け
- [詳細調整](docs/user/USER_GUIDE.md#詳細調整) と [配信ログと診断](docs/user/USER_GUIDE.md#配信ログと診断) — 映像・音声の復帰や VIIPER のボタン保持の設定、再試行・欠落の確認

このブランチのソースバージョンは **Windows 1.3.23 / Android 0.36** です。

UDP 配信では、Android が先着順の乱れた音声パケット（Opus 5 ms / 非圧縮 PCM 5 ms）を短時間並べ替えます。映像のデコーダー入力枠が埋まったときは短く再試行し、欠落時はキーフレームを要求します。Windows 側は音声を WASAPI キャプチャコールバックから UDP へ直接送出し、映像バースト送信待ちによる音声ジッターを抑えます。VIIPER 経由の短い連打・同時押しでは、ボタンに加えて `LT` / `RT` トリガー・キーボード・マウスクリックの押下と解放がそれぞれ USB ポーリングで読み取れる時間を確保します。

## 接続方式

| 接続方式 | 映像・音声とタッチ | 物理コントローラーの入力・振動 |
| --- | --- | --- |
| USB-C 直接接続 | USB デバッグの `adb reverse`（TLS/TCP 47990）。Android 10 以上では受信後に即時 ACK を要求し、非対応時は通常の TCP 受信を継続。配信中に切断された場合、同一 PC の LAN IP が分かれば通常 Wi-Fi（1 回線）へ自動で切り替えて再接続 | 同じ USB 接続でゲームパッド・マウス・キーボード入力と Xbox 360 振動を双方向送信 |
| 通常Wi-Fi（家庭内 LAN・USB テザリングを含む） | 既存のネットワーク 1 回線を使用 | **LAN (Wi-Fi)** を選ぶと配信先 PC へ直接送信。Bluetooth を選んだ場合は接続済みの RFCOMM（振動対応）／BT HID を優先し、未接続時は確認後に配信先 PC へ送信 |
| ホットスポット | Windows のモバイルホットスポット 1 回線を使用 | 同上 |
| 2回線 UDP×2 | 通常 Wi-Fi と PC ホットスポットの両方に映像と音声（Opus 5 ms または非圧縮 PCM 5 ms）を複製送信 | 同上 |
| 2回線 FEC分離 | 映像本体を PC ホットスポットへ、XOR FEC を通常 Wi-Fi へ送信。UDP 音声は両方へ送信 | 同上 |
| インターネットモード（Tailscale） | Tailscale 経由で LAN 外から接続。制御は Tailscale 内、映像・音声は Tailscale P2P。登録済み端末のみで、端末単位の許可と 6桁 PIN が必要。同一 LAN 内の常時起動ホスト経由で別 PC を遠隔起動（WoL 中継）してそのまま接続することも可能（[通信プロトコルとセキュリティ境界](docs/developer/protocol/ARCHITECTURE.md#9-インターネットモードtailscale-経由の遠隔接続) を参照） | 配信先 PC へ直接送信（LAN と同じ） |
| 映像なしで PC 操作 | Android の入力専用画面を使用 | Bluetooth RFCOMM（振動フィードバック対応）または HID |

ネットワーク配信の制御・タッチ入力は TLS/TCP 47990、PC の自動検出は UDP 47991 を使います。メディアは暗号化 UDP 47992（映像に XOR FEC 補正）を使い、UDP 経路を確立できなければ TLS/TCP に切り替わります。**2回線 UDP×2 / 2回線 FEC分離** には Wi-Fi 同時接続対応の Android 12 以降と、稼働中の PC ホットスポットが必要です。PC をルーターへ有線接続できず両方の無線経路が同じチャネルを使う場合、FEC分離は映像の二重送信を減らす選択肢です。 [Wi-Fi 接続手順](docs/user/USER_GUIDE.md#wi-fi-とその他のネットワーク接続)

初回は両端の 4 桁の確認コードを照合し、Windows 側で端末を承認します。登録済み端末は同じホストに承認なしで再接続でき、対応ホストからホットスポットの接続情報を暗号化同期できます。Windows サービスモード（`PocketFitRemoteService`、`LocalSystem`）では **UAC 確認画面や Windows ロック画面も配信し、そのまま操作**できます。ロック画面中の配信接続は登録済み端末に限られます。ファイアウォールの受信許可は通常 LAN ではプライベートプロファイルの同一サブネット、サービスモードのホットスポットでは稼働中のホットスポットのアドレスとサブネットに限定されます。Windows ホスト経由で XInput を使う場合は VIIPER と usbip-win2 を用意します。

画質は **USB（全 PC 共通）・1 回線（Wi-Fi）・2 回線** で別々に保存でき、480p／540p／720p／1080p／1440p、30／40／60／90／120 fps、1〜50 Mbps から選べます。既定値は USB・1 回線で **1080p / 60 fps / 20 Mbps**、2 回線で **1080p / 90 fps / 30 Mbps** です。登録済み PC を選ぶと、その PC 用の 1 回線／2 回線画質・モニター（実名・GPU・解像度付き一覧）・Wi-Fi モード・ホットスポット情報・Android 詳細調整値に自動で切り替わります。映像コーデックは **AV1 / HEVC（H.265）/ H.264** に対応し、Windows の GPU エンコーダーと Pocket Fit のハードウェアデコーダーに応じて自動選択・フォールバック（AV1 → HEVC → H.264）します。自動ビットレートを有効にすると、回線が混雑したときに映像のビットレートを下げ、安定したら設定した上限まで徐々に戻します。 [画質設定の手順](docs/user/USER_GUIDE.md#配信の画質を設定する)

## 弱い回線での配信品質維持

良い回線で最高画質を出すより、悪い回線でも映像と操作を途切れさせないことを優先します。ホテル Wi-Fi や不安定なモバイル回線向けに、次の仕組みがあります。

- **事前回線診断**: 接続前に実際の配信経路の UDP スループット・RTT・ジッター・ロス率を測り、推奨する解像度・FPS・ビットレートを出します（診断して接続／回線診断のみの 2 通り）。
- **適応ティア（動的 FPS・動的解像度）**: 配信中に回線が混雑したら、1080p60 → 1080p40 → 1080p30 → 900p30 → 720p30 → 540p30 → 480p30 のように一段ずつ画質を下げ、回復したらゆっくり戻します。下げるのは速く、上げるのは遅くするのが原則です。
- **適応型 FEC・選択的再送・パケットペーシング・適応型ジッターバッファ・高速再接続・入力の UDP 化**: パケットロスへの耐性と復旧を、回線状況に合わせて調整します。
- **FSR 1 による画質補完**: 解像度が下がったとき、端末側で表示解像度までアップスケールします。手動切り替えもできます。
- **検証用の設定**（`%ProgramData%\PocketFitRemote\service-settings.json`）: `udp_drop_percent`（UDP パケットロス再現、0〜50%）と `udp_bandwidth_limit_kbps`（送信帯域の上限、0＝制限なし、0〜50000 kbps）で、弱い回線を再現して適応ティアの動きを確認できます。

詳細は [通信プロトコルとセキュリティ境界](docs/developer/protocol/ARCHITECTURE.md#8-弱い回線での配信品質維持) と [Windows 送信側アーキテクチャ](docs/developer/video/windows/ARCHITECTURE.md#7-弱い回線での配信品質維持) を参照してください。

映像の取り込みは DXGI Desktop Duplication（`ddagrab`）を優先し、条件に応じて `gdigrab` に切り替えます。NVIDIA GPU で DXGI キャプチャが使え、2560×1440 の画面を 1440p で配信すると、縮小なしで映像を GPU 上のままエンコーダーに渡せます。配信するモニターを選べます。Android 側は既定で端末最大のリフレッシュレート（例: 144 Hz）を維持して VSync 待ちを短縮します。音声は WASAPI（イベント同期・MMCSS `Pro Audio`）で 48 kHz ステレオを取り込み、既定で **Opus 5 ms 低遅延（128 kbps、旧ホスト接続時は 10 ms へ自動互換）** に圧縮して配信します。Opus をオフにすると **5 ms 非圧縮 PCM（約 1.54 Mbps）を UDP / UDP×2 で直接配信**でき、エンコード・デコード遅延をゼロにできます。Pocket Fit 側の音声出力は既定で **ネイティブ AAudio（低遅延コールバック駆動、非対応環境は `AudioTrack` へ自動フォールバック）** を使い、再生開始バッファは **5〜120 ms** で調整できます。画質設定に **低遅延プリセット（1080p / 60 FPS / 25 Mbps / Opus 5ms / 35 ms / サブフレーム ON / AAudio ON）** を備えています。ゲームパッドモードでは **入力設定** から Xbox 360 振動（ランブル）をオンにすると、Pocket Fit のバイブレーションへフィードバックできます（既定オフ）。

マウスモードは **十字・WASD 1・WASD 2** から選べます。どちらの WASD プリセットでも、左スティックは常に **W A S D**、右スティックは通常カーソル移動で、`RT` レイヤーでは上下スクロールになります。WASD では `RT` と `LT` が固定のレイヤーキーです。トリガー同士の組み合わせは割り当て可能で、初期設定では `LT` を先に押してから `RT` で Shift、`RT` を先に押してから `LT` で Q を入力します。**START と SELECT を同時に押すとマウス ⇄ ゲームパッドが即時に切り替わります**（同時押し猶予は既定 45 ms、0〜150 ms で調整可）。十字 ⇄ 最後に選んだ WASD プリセットの切り替えは **`RT + RB`** です。配信中は右上に現在のモードとレイヤーを表示し、配信メニューから半透明の JIS オンスクリーンキーボードを開けます。 [ボタン割当・操作一覧](docs/user/USER_GUIDE.md#マウスモードの初期マッピング一覧)

## 開発用の起動

Windows の EXE・MSI と Android の APK を生成するコマンドは [ソースからビルド](docs/user/INSTALL.md#ソースからビルド) を参照してください。

Windows のコンソールホストは .NET 10 SDK があればリポジトリのルートから起動できます。

```powershell
dotnet run --project windows-host -- --help
dotnet run --project windows-host -- 192.168.0.10 'C:\ffmpeg\bin\ffmpeg.exe' nvenc --rfcomm
dotnet run --project windows-host -- --rfcomm
```

`192.168.0.10` は PC の対象インターフェースの IPv4 に置き換えます。対応エンコーダーは `nvenc`、`amf`、`qsv`、`cpu` です。コンソールで `a` を入力して承認、`d` で切断、`p` で PIN を再発行、`q` で終了します。

## 開発資料

- [開発者向けドキュメント（目次）](docs/developer/README.md) — 映像・音声と操作を、Windows 側・Android 側に分けた構成と設計
- [設計方針（概要）](docs/developer/OVERVIEW.md)
- [通信プロトコルとセキュリティ境界](docs/developer/protocol/ARCHITECTURE.md)

## ライセンス

自作コードは [MIT License](LICENSE) で公開しています。Windows 配布物に含まれる依存ライブラリおよび別途セットアップ時に取得する外部ツールのライセンスは [THIRD_PARTY_NOTICES.md](THIRD_PARTY_NOTICES.md) を参照してください。
