# #44　USB 配信の音声受信間隔と TCP 即時応答

2026-12-13、Pocket FIT Elite、adb reverse、TLS/TCP、AV1 1080p60 固定25 Mbps、
Opus 5 ms、AAudio/Fast、目標35 ms。各回約50〜51秒。[#43](usb-queue-43.md) と
同じ映像と連続音を使い、ホストでは ddagrab → CPU 縮小 → NVENC、送信間隔調整あり。

**Ping を1秒に維持し、Android の USB 接続でメッセージを読み終えるたびに
TCP_QUICKACK を要求した2回は、20 ms以上の音声受信空白とアンダーランがともに0件。**
再生バッファは増やしていない。検証後、Android 10 以上の USB 直接接続で採用した。
利用できない場合は要求を止め、従来の TCP 受信を継続する。Ping 周期は1秒のまま。

## 実測

空白は Android の連続する音声キュー投入処理の開始間隔。20 ms以上のときだけ記録した。
音声滞留はアプリ推定の平均 / 最大 ms。underruns は AAudio のカウンターで聴感上の回数とは異なる。

| 試行 | Ping 秒 | 即時応答要求 | 空白 ≥20 ms | ≥35 ms | 最長 ms | underruns | 音声滞留 ms |
|---|---:|---|---:|---:|---:|---:|---:|
| A | 1 | 無 | 83 | 60 | 47.58 | 20 | 38 / 45 |
| B | 1 | 無 | 未計測 | 未計測 | 未計測 | 32 | 38 / 46 |
| C | 1 | 無 | 未計測 | 未計測 | 未計測 | 19 | 38 / 47 |
| D | 1 | 無 | 87 | 68 | 48.39 | 37 | 38 / 46 |
| E | 1 | 無 | 68 | 52 | 51.90 | 26 | 38 / 46 |
| F | 1.7 | 無 | 48 | 37 | 49.58 | 15 | 37 / 46 |
| G | 1 | 有 | 0 | 0 | <20 | 0 | 32 / 38 |
| H | 1 | 有 | 0 | 0 | <20 | 0 | 31 / 36 |

B・C は配信中の logcat 回収と SurfaceFlinger 採取を停止し、終了後に要約を取得。
詳細タグも無効にしたため空白は未計測。アンダーランは残った。
E〜H は同一の検証 APK で条件だけ切り替えた。全8回で端末の映像欠落は0。

| 試行 | 実表示 fps | 表示間隔45 ms超 | 最大表示間隔 ms | デコーダー投入→表示 平均 / p95 ms |
|---|---:|---:|---:|---:|
| E | 57.00 | 8 | 58.33 | 16.91 / 20.53 |
| F | 57.33 | 14 | 75.00 | 16.73 / 20.46 |
| G | 58.30 | 1 | 50.00 | 16.75 / 20.46 |
| H | 57.98 | 0 | 41.67 | 16.54 / 20.41 |

## 原因の切り分け

- A・D・E の238件の空白のうち237件が Ping 送信後120 ms以内に終わった。
  120 msは観測後に選んだ集計窓。F でも変更後の周期に沿って48件中47件がこの範囲に入った。
- E の68件すべてで Android のパケット読み取りに15 ms超を要した。
  同じ音声パケットの PC 側の直前との間隔は、WASAPI コールバックで最大10.17 ms、
  エンコード後のキュー投入で10.17 ms、書き込み開始で10.35 ms、完了で10.52 ms。
  Android の統計処理は最長0.41 ms。E のアンダーラン増加を検出した16時点すべてで、
  直前10 ms以内に音声受信の空白が終わっていた。
- PC の書き込み完了から Android の読み取りまでに間隔が伸びている。
  遅延 ACK の関与と整合する。実際の ACK や adb 内部の滞留は直接測定していない。
  バッファ枯渇の検出時刻は再生スレッドがカウンターを確認した時刻。
  他機種、長時間の安定性、CPU・消費電力への影響は未確認。

## 再現

1. 採用前のコミット b967dd9 に基づく使い捨ての作業コピーに本ディレクトリの
   usb-audio-44.patch と audio_pipeline.py をコピーし、リポジトリ直下から
   `git apply tests/usb-audio-44.patch` を実行する。再現用パッチは USB の
   ビットレートを25 Mbpsに固定し、計測ログを追加する。配布ビルドには使用しない。
   Windows ホストと Android デバッグ APK をビルド。ホストには
   POCKETFIT_AUDIO_TRACE=1 と POCKETFIT_FRAME_TRACE=1 を設定し、POCKETFIT_PAD_FLASH は無効にする。
2. 接続先の端末、APK、トレース設定を確認して退避する。Android の log.tag.PocketFitAudioTrace、
   log.tag.PocketFitInput、log.tag.PocketFitWifiTrace を DEBUG にする。
   log.tag.PFSlowPing は F のみ DEBUG、log.tag.PFQuickAck は G・H のみ DEBUG、
   その他は INFO。アプリを再起動し、quick / slow の記録と quickack failed がないことを確認する。
3. 1セッションずつ CLI の標準出力を NAME.pc、端末ログを NAME.log に保存する。
   ホストは切断時に音声の時刻を出力するので正常終了する。収録上限は24,000パケット。
   試験後に端末・ホスト・サービスを復元する。映像は [#41 の方法](frame-pipeline-41.md) で集計。
4. 例として `python -B tests/audio_pipeline.py --frequency 10000000 .local/issue44/paceusbE .local/issue44/paceusbslowF .local/issue44/paceusbquickG .local/issue44/paceusbquickH`。
   周波数は PC の Stopwatch.Frequency を使う。USB TCP の音声順序で対応付け、
   空白時のサイズを照合する。時計の異なる機器の時刻は直接引かない。
   空白0件を判定するときは音声トレース有効とログの完全性を事前確認する。
