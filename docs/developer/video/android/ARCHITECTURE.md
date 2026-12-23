# 映像・音声（Android 受信側）アーキテクチャ

Pocket Fit（Android）が、映像と音声を受信して再生するまでの構成です。判断の背景と端末の制約は [DESIGN.md](DESIGN.md)、通信の仕様は [protocol](../../protocol/ARCHITECTURE.md)、送信側は [video/windows](../windows/ARCHITECTURE.md) を参照してください。

## 1. 映像

- **受信**: `UdpMediaReceiver.java` が、リプレイの判定、FEC の復元、フレームの組み立て、選択的再送要求（`RetransmitRequest (27)`、100 ms 遅延予算内で初回のみ最大 8 シャード）、UDP 入力送信（`KindInput = 5`）、回線診断プローブ受信（`KindProbe = 6`）を担当します。2 回線は UDP×2 と 2 回線 FEC 分離（`fecsplit`）の両方に対応し、UDP×2 のときは 2 経路から先に届いたコピーを採用します。映像のシャードと FEC の復元結果は、最大 4 枚・合計 2 MiB の再利用バッファプールで組み立てます。
- **デコーダーへの投入と出力**: `StreamMedia.java` は、`MediaCodec` への入力（初回の `startDecoder()`、解析、`dequeueInputBuffer`、`queueInputBuffer`）を専用スレッド（`PocketFit video input`）で、出力（`render()`）を `PocketFit video output` スレッドで行います。
  - 受信スレッドと入力スレッドの間は、容量可変（`VIDEO_QUEUE_CAPACITY`、既定 2・範囲 1〜4 ピクチャ）の有界キューでつなぎ、プールは `容量 + 1` 枚で再利用します。
  - デコーダー起動・ABR レート変更・フォーマット変更の直後 1 秒間は、キュー先頭滞留が 80 ms 未満なら最大 8 ピクチャ未満までバースト受け入れを許可します。USB 接続かつ容量 2 のときは先頭滞留 1 ms 未満なら 3 枚目を受け入れます。
  - 帯域外 CSD が不要な AV1 は、`feedLoop()` 開始時に受信前へ先行して `startDecoder` を起動します。
  - キーフレームが必要になったときは、世代番号付きの `needKey` で古い世代のピクチャを破棄して復帰します（キュー溢れ時でも新フレーム自体がキーフレームなら新世代で保持します）。
  - 入力枠を取得できないときは、投入キューに入った時刻を基準に決めた期限と再試行回数の範囲で待ちます。期限内に投入できないとき、または映像の欠落を検出したときは、キーフレーム要求を送って復帰します。
  - 出力側では 64 要素リングの `FrameTiming`（予算 100 ms）で PTS と投入時刻・世代を管理し、複数出力が溜まったら最新以外を破棄、旧世代や 100 ms 超過フレームも描画せず破棄して直前の正常映像を保持します。
- **MediaCodec の設定**: `KEY_LOW_LATENCY`、`KEY_PRIORITY=0`、`KEY_OPERATING_RATE`、Qualcomm の `vendor.qti-ext-dec-low-latency.enable=1` などを使い、Qualcomm の `c2.qti.av1.decoder.low_latency` などの低遅延デコーダーを優先します。
- **定常フレームの解析**: デコーダーの起動後は、H.264 / HEVC の NAL 走査を、最初の VCL NAL が見つかった時点で打ち切ります。キーフレームの判定は共通化しています。
- **表示**: 既定（`MAX_REFRESH_RATE=1`）では、`preferredRefreshRate` に端末の最大リフレッシュレート（例: 144 Hz）を設定して維持し（`Surface.setFrameRate` は呼びません）、`SurfaceFlinger` の VSync 待ちを短縮します。`MAX_REFRESH_RATE=0` のときは、`playbackRefreshRate`（60 FPS 時に端末が 120 Hz なら 120 Hz を維持）と `Surface.setFrameRate`（API 30 以降、フレーム補間 ON かつ 30 fps なら 60 Hz、それ以外は配信 FPS）を使います。
- **サブフレームの再組み立て**: `H264Subframes.java` が、7 バイトのヘッダー（`0xff` + flags + part + pictureId）をもとに、ピクチャを再組み立てします。完全なピクチャ（Annex B または AV1 OBU 列）にしてから、投入キューを経由して `MediaCodec` に渡します。欠けたピクチャは破棄して、次のキーフレームを待ちます。

## 2. 音声

- **受信とキュー**: `StreamAudio.java` は、受信データを `Arrays.copyOf` でコピーして、有界の `ArrayDeque` に入れます。専用の `writer` スレッド（`THREAD_PRIORITY_URGENT_AUDIO`）が再生するので、映像の処理に影響されません。
- **UDP の順序整理**: `AudioPacketOrder.java` が、音声のシーケンス番号に欠番があるとき到着済みの後続パケットを短時間（既定 `audioGapWaitMs` = 4 ms、先行最大 `audioMaxForwardPackets` = 3 パケット）だけ保留して順序を整えます。音声は、パケットの重複を確認したあと、映像の組み立て用のロックの外で処理します。
- **出力**: 既定では、ネイティブの JNI（`libpocketfit_aaudio.so`、`android-client/src/main/cpp/aaudio_output.c`、`zig cc` でビルド）による **AAudio の低遅延コールバック出力** を優先します。
  - `PERFORMANCE_MODE_LOW_LATENCY`、`SHARING_MODE_EXCLUSIVE` の要求、ハードウェアバッファは 2 バースト分、ロックフリーの SPSC リングで、ルートが変わると自動で再接続します。
  - 非対応の環境では、`AudioTrack`（`PERFORMANCE_MODE_LOW_LATENCY`）へ自動でフォールバックします。
  - どちらも、ネイティブの 48 kHz 固定で駆動し、インプロセスの線形補間リサンプル（+0.8% / +2.0%）で、総滞留量を目標値へ近づけます。
  - タイムスタンプから、HAL の出力遅延を推定して計測し、ライブ統計と配信ログに出力します。
- **再生の開始バッファ**: 5〜120 ms で調整できます。ワンタップのプリセット（超低 18 ms / 映像 35 ms / 標準 60 ms / 音声 100 ms）があります。

## 3. 経路と設定

- **ホットスポット接続と副回線**: `SecondaryWifiLink` が、UDP×2・2 回線 FEC 分離・ホットスポット単体（未直結時）で PC ホットスポットへのローカル接続を要求します。登録済み PC からは接続前に `StreamClient.fetchHotspotCredentials` が TLS 経由で `HSYNC2`（旧ホストは `HSYNC` へフォールバック）により SSID・パスフレーズ・認証方式を同期し、`HotspotConfig` で解釈します。副回線スキャン中は Wi-Fi 低遅延ロックを一時解放し、接続後に再取得します。
- **USB 接続と切断時フォールバック**: USB-C（`adb reverse` TCP `127.0.0.1:47990`）では、Android 10（API 29）以降で `UsbQuickAck` が受信ごとに `TCP_QUICKACK` を設定して遅延 ACK を抑止します。USB 配信中に切断された場合は、`UsbFallback` と `MainActivity.switchToSingleWifi` が USB の TLS 証明書指紋に一致する登録済み LAN IP を探し、Wi-Fi 1 回線へ自動切替します。
- **ホスト検出**: `HostDiscovery.java` は `PFR-DISCOVER2` を優先して送ります。V1 だけを返した相手には、ユニキャストで V2 を再確認します。
- **PC ごとの設定と USB プロファイル**: `RemotePrefs` は、現在選択している登録済みホストの証明書フィンガープリントの先頭 16 桁を設定キーに付けます。画質プロファイルは **USB / 1 回線（Wi-Fi） / 2 回線** の 3 つに分かれ、1 回線・2 回線の画質プロファイル、モニター、Wi-Fi モード、ホットスポット情報、詳細調整の値を PC ごとに保持します（個別値がないときは従来の共通キーにフォールバックし、画質画面から個別値を削除可能）。一方、**USB プロファイル**、入力設定、音量、ミニ統計、モード表示バッジ、サブフレームの優先、ローカルカーソルは端末共通（全 PC 共通）です。
- **診断**: ライブ統計と配信ログに、デコーダーの再試行、キーフレーム要求、音声の欠番待ちのカウンターを記録します。

## 4. 主要モジュール

- **配信メディア**: `StreamClient`、`StreamMedia`、`FrameTiming`、`MediaOffer`、`StreamStats`、`StreamAudio`、`AudioPacketOrder`、`NativeAudioOutput`（`aaudio_output.c`）、`UdpMediaReceiver`、`H264Subframes`、`SecondaryWifiLink`、`HotspotConfig`、`UsbQuickAck`、`UsbFallback`、`HostDiscovery`、`SessionLogStore`、`Wire`、`DeviceKeys`、`NetworkProbe`、`GlVideoRenderer`
- **画面・UI**: `MainActivity`（ライフサイクル、配信中 Back ガード、USB→Wi-Fi 1 回線自動切替、LAN 入力フォールバック提案）、`HomeScreenController`（2 カラムのホーム画面）、`PlaybackOverlayController`（映像表示、HUD、左右端ジェスチャ除外、画面固定 / Lock Task、右上のモードバッジ、回線診断進捗バー、トースト）、`LocalCursorView`（クライアント側予測付きローカルカーソル描画）、`QualitySettingsDialog`・`QualityImpactPanel`（リアルタイム 4 ゲージ・セレクトピッカー・コントローラーフォーカス対応の画質・音声設定）、`SettingsDialogs`（詳細調整・接続の詳細）、`UiKit`、`RemotePrefs`

入力まわりのモジュールは、[input/android](../../input/android/ARCHITECTURE.md) を参照してください。

## 5. 弱い回線での受信側の対応

プロトコル全体の概要は [protocol/ARCHITECTURE.md](../../protocol/ARCHITECTURE.md#8-弱い回線での配信品質維持) を、ホスト側の判断ロジックは [video/windows](../windows/ARCHITECTURE.md#7-弱い回線での配信品質維持) を参照してください。

### フォーマット変更への追従（`VideoFormat (28)`）

ホストが配信中に解像度・FPS を変えるとき、切り替え前に `VideoFormat`（幅・高さ・FPS・ビットレート）が届きます。`StreamMedia` は次のように対応します。

- キューに残った旧フォーマットのフレームを破棄し、`needKey` を立てて新しいキーフレームを待ちます。切り替え中は最後のフレームを表示し続けます（真っ黒にしません）。
- デコーダーと GL レンダラーを、新しい入力サイズで作り直します。`KEY_MAX_WIDTH` / `KEY_MAX_HEIGHT` は安全網として使います。
- フレーム補間が有効なときは、フォーマット変更で補間が切れないよう、レンダラーを作り直す際に補間設定を引き継ぎます。補間が有効な場合は、アップスケールなし（直接表示）のときでもレンダラーを作ります。
- 期待 FPS・表示のリフレッシュレート・デコード期限を、新しい FPS に合わせて更新します。FPS だけの変更では、デコーダーの作り直しは不要です。
- 事前診断の上書き接続時は、ホストが回復上限を知れるよう `MediaOffer.hello` が `maxfps<N>` / `maxh<N>` トークンを送ります。

### FSR 1 による画質補完（`GlVideoRenderer.java`）

- 解像度が下がったとき、アップスケールモードが未設定なら、FSR 1 をセッション限定で自動的に有効化し、表示解像度までアップスケールします。ユーザーが選んだモードがあるときは、それを優先します。一度自動で有効になったら、そのセッション中はオンのままです（回復して 1:1 になっても、FSR 1 はほぼパススルーです）。
- 詳細調整（`USE_GL_RENDER`）では 0=直接表示 / 1=バイキュービック / 2=FSR 1 / 3=SGSR 1 の 4 モードを選べます。画質ダイアログのトグルは FSR 1（2）と直接表示（0）を切り替えます。GL の初期化に失敗したときは、直接表示にフォールバックします。

### フレーム補間

30 fps の映像を `Choreographer` VSync 駆動のクロスフェードで 60 fps 相当に補間します（約 33 ms の遅延）。アップスケール（FSR 1 等）と独立して併用できます。16×16 FBO 差分でシーン切り替え・テキスト変化を検知して補間を抑制し、`FrameTiming.BUDGET_MS`（100 ms）超過時はブレンド・スワップを抑止します。画質ダイアログ専用（詳細調整には表示しません、`USE_INTERPOLATION`、既定オフ）で、セッションごとに設定を読み直します。

### CQP によるキーフレームのちらつき対策

キーフレームの画質が周期的に脈打つちらつきに対し、ホスト側で大きな VBV（AMD AMF かつ固定レート時は CQP QP 28）に切り替える対策があります。HELLO の `vbvbig` トークンで要求し、画質ダイアログ専用トグル（`LARGE_VBV_BUFFER`、既定オフ、詳細調整には表示しません）から切り替えられます。CQP を有効にすると、ビットレートスライダーは上限（キャップ）になります。

### 適応型ジッターバッファ

到着間隔の変動（ジッター）から、並べ替えの猶予を 5〜50 ms のあいだで調整します。ジッターの EWMA（α=0.125）を 2 秒ごとに評価し、ジッターが猶予の半分を超えたら 2 ms 増やし、15% 未満なら 2 ms 減らします。良い回線ではジッターが少なく、体感の差は出にくいことが実機で確認されています。

### 高速再接続

予期せぬ切断時、USB 配信確立後であれば先に `UsbFallback` / `switchToSingleWifi` による Wi-Fi 1 回線への自動切替を試みます。それ以外で再生中かつ画面が有効なら、最大 5 回まで自動で再接続します（2 / 4 / 6 / 8 / 10 秒の間隔）。プローブ専用セッションの終了は、再接続の対象外です。実機では、Wi-Fi を切って入れ直した際に約 2 秒で自動再接続し、画面はそのままでした。

### 入力の UDP 化

絶対ポインタ（モード 0/1）のみ、UDP（Kind 5）で送ります。ゲームパッド・キーボード・相対ポインタは TCP のままです。UDP 送信に失敗したときは TCP にフォールバックします。設定に「ポインタ入力を UDP で送る」切り替えがあり、既定オンです。オフにすると、ホストが `udpinput` を広告していても TCP で送ります。

### 事前回線診断（`NetworkProbe.java`）

ホーム画面の「回線診断」ボタンから、「診断して接続」または「回線診断のみ」を選びます。

- **測定**: ホストの既定は 1 / 2 / 4 / 6 / 8 / 10 / 15 / 20 / 30 Mbps の 9 段階・各 2 秒（計 18 秒）で、進捗バーはホスト通知の段階数×段階時間で進みます。段階ごとのロス率・ジッターを計測し、ロス率 1% 未満を満たす最高の段階を安定帯域として、映像ビットレートは安定帯域の 67% を推奨します。
- **結果**: 回線状態・安定帯域・平均 RTT・パケットロス率・ジッター・推奨配信設定を表示し、ホスト IP ごとに保存します。「診断して接続」では、現在モードのプロファイルの解像度・FPS・ビットレートを上書きして自動的に開始します。
- **注意**: 診断中の RTT が「-」になることがあります（ホストがプローブ処理で TCP をブロックし、PONG を返さないため）。Tailscale の P2P／DERP 判別は未実装で、結果では「不明」になります。

### フィードバック（`NetworkFeedback (15)`）

1 秒ごとに（直近 2 秒以内に PONG を受信している場合）回線状態をホストへ送ります。ホストが `adfec` を広告している場合は 16 バイト（RTT + 到着 FPS + `lostPermille` + `recoveredPermille`）、それ以外は 8 バイトの互換形式です。`lostPermille` は、FEC・再送のあとで復元できなかったフレームの割合（1000 分率）です。
