# 通信プロトコルとセキュリティ境界

Windows ホストと Android クライアントの間で共通の仕様です。現行バージョンは Windows v1.3.22 / Android v0.36 です。各側の実装は [video/windows](../video/windows/ARCHITECTURE.md)、[video/android](../video/android/ARCHITECTURE.md)、[input/windows](../input/windows/ARCHITECTURE.md)、[input/android](../input/android/ARCHITECTURE.md) を参照してください。

## 1. ポートとファイアウォール境界

| ポート | 用途 | 暗号化・認証 |
| --- | --- | --- |
| TCP `47990` | 認証・制御・入力・振動・ホットスポット情報同期・USB 配信・UDP フォールバック・旧ホスト PCM 音声 | TLS 1.2/1.3 + ECDSA P-256 |
| UDP `47991` | LAN 自動検出（`PFR-DISCOVER2` / `PFR-HOST2`、旧版は末尾 `1`） | プライベート IP 制限 |
| UDP `47992` | Wi-Fi 低遅延メディア転送（映像シャードと XOR FEC、Opus 5 ms / 10 ms または 5 ms 非圧縮 PCM 音声） | セッション鍵 AES-256-GCM、カウンターによるリプレイ保護 |

`PFR-HOST2` はホスト名・IPv4・ポート・証明書指紋に加え、ホットスポット状態を返します。状態は `off`、`self:<SSID>`（ホットスポット側から探索した場合）、または `on:<IPv4>:<SSID>` です。

## 2. ネットワーク境界と認証

- **受信 IP 制限**: `HostNetwork.IsLocal` で、プライベート IPv4（RFC 1918 / Link-Local / Loopback）以外の接続と UDP 探索を拒否します。
- **Windows ファイアウォール**: 通常 LAN の規則は、TCP 47990 / UDP 47991 / UDP 47992 をプライベートプロファイルの `LocalSubnet` に許可します。サービスの配信ワーカーは、配信を待ち受けるホットスポットが稼働している間、同じポートに Public プロファイルの無線向け規則を追加します。対象 EXE、ホットスポット側のローカル IPv4（探索にはブロードキャストも含む）、接続元のホットスポットサブネットを指定し、ホットスポットや配信待ち受けの停止時に削除します。
- **認証と暗号化**: TLS 1.2 / 1.3 上で行います。ECDSA P-256 鍵によるチャレンジ・レスポンス認証と初回の 4 桁確認コード承認を使い、`TrustedDevices` 登録後は再承認を省きます。UDP メディア用の 256-bit ランダム鍵と 64-bit セッション ID は TLS 上で交換し、UDP パケットを **AES-256-GCM** で認証暗号化します。
- **ホットスポットの接続情報**: 証明書指紋でホストを確認した TLS 接続上で、端末鍵の認証と `TrustedDevices` の登録確認を通過した端末に返します。UDP 探索応答に含まれる接続情報は、ホットスポットの状態・IPv4・SSID までです。
- **ロック画面保護**: `Default` 以外のデスクトップ（ロック画面・サインイン画面）中は、登録済み端末のみ接続を許可し、新規ペアリングや承認を拒否します。

ローカル権限昇格の対策（`LocalSystem` で動かすための多層防御）は [video/windows/ARCHITECTURE.md](../video/windows/ARCHITECTURE.md) の「セキュリティ」を参照してください。

## 3. `Wire` パケット種別

`windows-host/Wire.cs` と `android-client/.../Wire.java` が対応します。

- `Hello (1)` / `Ready (2)` / `Error (3)` / `Video (4)` / `Audio (5)` / `Pointer (6)` / `Ping (7)` / `Pong (8)` / `Gamepad (9)` / `Challenge (10)` / `Proof (11)` / `PairingRequired (12)` / `Paired (13)` / `Keyboard (14)` / `NetworkFeedback (15)` / `VideoRate (16)` / `Rumble (17)`（2B、`[left, right]`） / `KeyframeRequest (18)`（0B） / `HotspotConfig (19)`
- 配信経路は、5B のヘッダとペイロードを単一バッファで送り、TLS レコード数を最小にします。

### 入力パケット

- **マウスボタン**（`Pointer = 6`、`movement == 2`）: `report[1]` に 5 ビット（`0..31`）を使います。bit0 = 左、bit1 = 右、bit2 = 中、bit3 = 戻る（`XBUTTON1`）、bit4 = 進む（`XBUTTON2`）。古いクライアントは `0..3` だけを送るため、互換性があります。
- **キーボード状態**（`Keyboard = 14`）: 状態スナップショット方式です。ペイロードは 7 バイトで、`[modifierMask][vk1..vk6]` です。`modifierMask` は bit0 = LCtrl、bit1 = LShift、bit2 = LAlt、bit3 = LWin です。`vk1..vk6` は、押下中の Windows Virtual-Key（未使用は `0`、最大 6 キー）です。受信側は前回との差分から `KEYDOWN` / `KEYUP` を発行し、空集合で全キーを解放します。
- **RFCOMM 入力プロトコル**: `PFR-RFCOMM4` は、`Pong` の 1 バイトで仮想 Xbox パッドの準備状態（`0` または `1`）を通知します。旧ホストには、`PFR-RFCOMM3`（`Rumble` 対応）、`PFR-RFCOMM2`（キーボード対応）、`PFR-RFCOMM1` の順で接続します。古いホストでは、キーボード送信を無効にし、マウスボタンも `0..3` に制限します。

## 4. `PFR2` ハンドシェイクと `READY` 応答

- **クライアント要求**（機能トークン、`+` 区切り）: `av1` / `hevc` / `h264`、`abr`、`opus`、`opus5`、`udppcm`、`udp`、`dualudp`、`rumble`、`subframe`。旧ホストが拒否した場合は、新しい音声トークンから順に落として、互換モードで再接続します。
- **ホスト応答**（`READY`）:
  - 0〜6 行目: `width`, `height`, `audioRate`, `channels`, `fps`, `monitorCount`, `activeMonitor`
  - 7 行目: 確定コーデック（`av1` / `hevc` / `h264`）
  - 8 行目: `+` 区切りの有効機能（`abr`、`opus`、`opus5`、`udppcm`、`rumble`、`subframe`、`udp=<port>:<sessionIdHex8B>:<keyBase64Url_32B>`、`altudp=<ホットスポット IPv4>`）

### サブフレームのペイロード

`subframe` を双方が指定すると、映像ペイロード（H.264 / HEVC / AV1）は、従来の完全なピクチャか、7 バイトのヘッダー付き断片になります。

- 1 バイト目 `0xff`: 断片の識別子。Annex B の先頭 `0x00`、AV1 OBU の先頭 `0x00..0x7E` のいずれとも衝突しません。
- 2 バイト目: 開始・終了・キーフレームのビット。
- 3 バイト目: 0 始まりの断片番号。
- 残りの 4 バイト: ピクチャ ID（ビッグエンディアン）。

TCP の `Video` と UDP の映像シャードは、同じペイロード形式を使います。

## 5. ホットスポット接続情報の同期

クライアントは、配信とは別の TLS 接続で `PFR2\n<端末名>\nHSYNC\n-\n<端末公開鍵>` を `Hello` として送ります。ホストは `Challenge` / `Proof` で端末鍵を確認し、登録済みの端末に `HotspotConfig`（UTF-8 の `SSID\nパスワード`）を返します。Android は、保存情報が足りないときのほか、保存済み情報でホットスポットに接続できなかったときにも同期し、変更があれば再試行します。

## 6. UDP `47992` のパケット構造

`UdpMediaSession.cs`（Windows）と `UdpMediaReceiver.java`（Android）が対応します。

- **外側フレーム**: `[0..7] sessionId (8B)` + `[8..15] nonceCounter (uint64 BE)` + `AES-256-GCM 暗号文` + `GCM Tag (16B)`
  - AAD は先頭 16B、Nonce（12B）は `sessionId[0..3]` + `nonceCounter (8B BE)` です。
  - カウンターの領域は、ホスト送信が最上位ビット `0`、クライアントの主回線が上位 2 ビット `10`、副回線が `11` です。ホストはクライアントの経路ごとに最大カウンターを保持し、Android は両受信経路で共通のスライディングウィンドウを使います。
- **平文の種別**:
  - `1 (KindHello)`: 1B。クライアントからホストへの到達確認で、2 秒ごとのキープアライブも兼ねます。主回線の送信元 IP は TLS ピアと一致し、副回線はホットスポットのサブネットに属する必要があります。副回線から 6 秒を超えて受信がなければ、ホストはその送信先を外します。
  - `2 (KindAudio)`: `[0]=2`、`[1..4]=audioSeq (uint32 BE)`、`[5..]=Opus パケット（5 ms / 10 ms、128 kbps）または非圧縮 5 ms ステレオ PCM（960 B）`。受信側は、すでに処理したシーケンス以前の音声を破棄します。
  - `3 (KindVideoData)`: `[0]=3`、`[1..4]=frameId`、`[5..6]=shardIdx`、`[7..8]=totalShards`、`[9..10]=fecGroupSize (8)`、`[11..14]=frameTotalLen`、`[15..]=データ（最大 1280B）`
  - `4 (KindVideoFec)`: `[0]=4`、`[1..4]=frameId`、`[5..6]=groupIdx`、`[7..8]=totalShards`、`[9..10]=fecGroupSize (8)`、`[11..14]=frameTotalLen`、`[15..]=1280B のインターリーブ XOR パリティ`。シャード `s % numGroups == groupIdx` をカバーし、連続 `numGroups` パケットまでの Wi-Fi バースト欠損を即時に復元します。

## 7. 2 回線構成のデータ経路

- **UDP×2**: 同時接続に対応した Android で、通常 Wi-Fi を主回線にし、`SecondaryWifiLink` が PC ホットスポットへのローカル接続を要求します。TLS/TCP は主回線を使い、ホストは、映像シャード、FEC パリティ、音声（Opus / 5 ms PCM）の同じ暗号化データグラムを、両方の UDP 経路へ送ります。Android は、両経路から先着した有効なコピーを処理し、同じカウンターのパケットを重複排除します。副回線を確立できない場合や失った場合は、主回線で配信します。ホットスポット単体の接続では、ホットスポット側のネットワークを TLS/TCP と UDP の両方に使います。
- **2 回線 FEC 分離**: 完全無線構成向けの選択肢です。映像シャードを PC ホットスポット経路へ、復元用の XOR FEC パケットを通常 Wi-Fi 経路へ振り分けます。UDP 音声は両経路へ複製するので、UDP×2 より映像本体の二重送信を抑えられます。片方の UDP キープアライブが約 6 秒途絶えた場合は、残った経路へ映像本体と FEC を送ります。制御用の TLS 接続が切れた場合は、セッションを終了します。FEC 分離に対応しないホストには、従来の UDP×2 として再接続します。
