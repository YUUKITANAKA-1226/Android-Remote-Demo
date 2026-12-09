# 映像・音声（Android 受信側）アーキテクチャ

Pocket Fit（Android）が、映像と音声を受信して再生するまでの構成です。判断の背景と端末の制約は [DESIGN.md](DESIGN.md)、通信の仕様は [protocol](../../protocol/ARCHITECTURE.md)、送信側は [video/windows](../windows/ARCHITECTURE.md) を参照してください。

## 1. 映像

- **受信**: `UdpMediaReceiver.java` が、リプレイの判定、FEC の復元、フレームの組み立てを担当します。UDP×2 のときは、2 つの経路から先に届いたコピーを採用します。映像のシャードと FEC の復元結果は、再利用できる連続バッファで組み立てます。
- **デコーダーへの投入**: `StreamMedia.java` は、`MediaCodec` への入力（初回の `startDecoder()`、解析、`dequeueInputBuffer`、`queueInputBuffer`）を、受信スレッドとは別の専用スレッド（`PocketFit video input`）で行います。
  - 受信スレッドと入力スレッドの間は、容量 2 ピクチャの有界キューでつなぎます。
  - ピクチャのバッファは、3 枚のプールで再利用します。
  - キーフレームが必要になったときは、世代番号付きの `needKey` で、古い世代のピクチャを破棄して復帰します。
  - 入力枠を取得できないときは、投入キューに入った時刻を基準に決めた期限と再試行回数の範囲で待ちます。期限内に投入できないとき、または映像の欠落を検出したときは、キーフレーム要求を送って復帰します。
- **MediaCodec の設定**: `KEY_LOW_LATENCY`、`KEY_PRIORITY=0`、`KEY_OPERATING_RATE`、Qualcomm の `vendor.qti-ext-dec-low-latency.enable=1` などを使い、Qualcomm の `c2.qti.av1.decoder.low_latency` などの低遅延デコーダーを優先します。
- **定常フレームの解析**: デコーダーの起動後は、H.264 / HEVC の NAL 走査を、最初の VCL NAL が見つかった時点で打ち切ります。キーフレームの判定は共通化しています。
- **表示**: 既定（`MAX_REFRESH_RATE=1`）では、60 / 90 FPS の配信でも、端末の最大リフレッシュレート（例: 144 Hz）を維持し、`SurfaceFlinger` の VSync 待ちを短縮します。配信中は、`preferredRefreshRate` と `Surface.setFrameRate`（API 30 以降）で、表示のリフレッシュレートを合わせます。
- **サブフレームの再組み立て**: `H264Subframes.java` が、7 バイトのヘッダー（`0xff` + flags + part + pictureId）をもとに、ピクチャを再組み立てします。完全なピクチャ（Annex B または AV1 OBU 列）にしてから、投入キューを経由して `MediaCodec` に渡します。欠けたピクチャは破棄して、次のキーフレームを待ちます。

## 2. 音声

- **受信とキュー**: `StreamAudio.java` は、受信データを `Arrays.copyOf` でコピーして、有界の `ArrayDeque` に入れます。専用の `writer` スレッド（`THREAD_PRIORITY_URGENT_AUDIO`）が再生するので、映像の処理に影響されません。
- **UDP の順序整理**: 音声のシーケンス番号に欠番があるときは、到着済みの後続パケットを短時間だけ保留して、順序を整えます。音声は、パケットの重複を確認したあと、映像の組み立て用のロックの外で処理します。
- **出力**: 既定では、ネイティブの JNI（`libpocketfit_aaudio.so`、`android-client/src/main/cpp/aaudio_output.c`、`zig cc` でビルド）による **AAudio の低遅延コールバック出力** を優先します。
  - `PERFORMANCE_MODE_LOW_LATENCY`、`SHARING_MODE_EXCLUSIVE` の要求、ハードウェアバッファは 2 バースト分、ロックフリーの SPSC リングで、ルートが変わると自動で再接続します。
  - 非対応の環境では、`AudioTrack`（`PERFORMANCE_MODE_LOW_LATENCY`）へ自動でフォールバックします。
  - どちらも、ネイティブの 48 kHz 固定で駆動し、インプロセスの線形補間リサンプル（+0.8% / +2.0%）で、総滞留量を目標値へ近づけます。
  - タイムスタンプから、HAL の出力遅延を推定して計測し、ライブ統計と配信ログに出力します。
- **再生の開始バッファ**: 5〜120 ms で調整できます。映像優先・音声優先のプリセットもあります。

## 3. 経路と設定

- **UDP×2 の副回線**: `SecondaryWifiLink` が、PC ホットスポットへのローカル接続を要求します。ホットスポットへの接続を試したあと、Wi-Fi の低遅延ロックを取得して、配信を開始します。
- **ホスト検出**: `HostDiscovery.java` は `PFR-DISCOVER2` を優先して送ります。V1 だけを返した相手には、ユニキャストで V2 を再確認します。
- **PC ごとの設定**: `RemotePrefs` は、現在選択している登録済みホストの、証明書フィンガープリントの先頭 16 桁を、設定キーに付けます。画質プロファイル、モニター、Wi-Fi モード、ホットスポット情報、詳細調整の値を、PC ごとに保持します。個別の値がないときは、従来の共通キーにフォールバックします。画質画面から、その PC の個別の値を削除して、既定値に戻せます。入力設定、音量、ミニ統計、サブフレームの優先は、端末共通のままです。
- **診断**: ライブ統計と配信ログに、デコーダーの再試行、キーフレーム要求、音声の欠番待ちのカウンターを記録します。

## 4. 主要モジュール

- **配信メディア**: `StreamClient`、`StreamMedia`、`StreamStats`、`StreamAudio`、`NativeAudioOutput`（`aaudio_output.c`）、`UdpMediaReceiver`、`H264Subframes`、`SecondaryWifiLink`、`HostDiscovery`、`SessionLogStore`、`Wire`、`DeviceKeys`
- **画面・UI**: `MainActivity`（ライフサイクルと全体の制御）、`HomeScreenController`（2 カラムのホーム画面）、`PlaybackOverlayController`（映像表示、HUD、右上のモードバッジ、トースト）、`SettingsDialogs`（画質・詳細調整・接続の詳細）、`UiKit`、`RemotePrefs`

入力まわりのモジュールは、[input/android](../../input/android/ARCHITECTURE.md) を参照してください。
