# #40 NVENC の映像ビットレート変更

RTX 5060 Laptop GPU（610.88）では AV1 の動的変更に対応し、同じセッションで
5 → 2 → 5 Mbps に追従した。専用プロセスの再起動と比べ、切替時の出力間隔は
平均 235.5 ms から 17.0 ms に短縮した。各方式 1 試行、切替 2 回の予備測定。

| 方式 | 切替間隔 平均 / 最大 (ms) | 全区間で 50 ms 以上の間隔 | 映像 Mbps |
| --- | ---: | ---: | --- |
| 専用 NVENC 動的変更 | 17.0 / 17.1 | 0 | 4.89 → 1.97 → 4.91 |
| 専用 NVENC 再起動 | 235.5 / 243.6 | 2 | 4.88 → 1.91 → 4.88 |
| FFmpeg 再起動 | 179.7 / 188.8 | 2 | 5.00 → 1.99 → 5.00 |
| 初回変更で失敗を注入し以後は再起動 | 253.7 / 260.1 | 2 | 4.89 → 1.90 → 4.88 |

## 測定方法と限界

FFmpeg testsrc2 の BGRA 60 枚を反復し、1920×1080、60 fps、GOP 60、
CBR、VBV 500 kbit で各段階 180 枚を入力。全方式で 540 枚の出力を確認。
親プロセスが標準出力からフレーム末尾を読んだ時刻を記録し、180→181 枚目と
360→361 枚目の間隔を集計した。通常の 1 フレーム分の時間も含む。
各区間の末尾 120 枚のペイロード量を実時間で割った。FFmpeg は -re で入力を制御。
再起動は各区間でプロセス終了を待って再生成する。実配信の DXGI 再取得や
強制終了の時間は含まない。正式採用後は専用経路の通常 CLI も 1〜50 Mbps を受け付ける。

失敗注入は再設定呼び出し直前で例外を発生させる。能力なし・API エラーと同じ
終了コード 42 を親が受け、未処理区間から再起動する。非対応 GPU は未試験。
キーフレーム要求は送っていない。UDP 送信量、端末での欠落・表示停止、
キーフレーム再要求、音声 underrun は実配信で別途比較する必要がある。

## 再現手順

Windows、Zig 0.17.1、Python 3.12、FFmpeg 9.1、NVENC 13 系ヘッダーを使用。
リポジトリ直下の PowerShell で実行する。映像キャッシュに約 475 MiB 必要。

```powershell
zig c++ -std=c++20 -O2 -I.local/nv-codec-headers/ffnvcodec tests/nvenc-rate/probe.cpp -ld3d11 -ldxgi -ldxguid -o .local/rate.exe
$ffmpeg = '.local/ffmpeg-9.1-essentials_build/bin/ffmpeg.exe'
python tests/nvenc-rate/run.py $ffmpeg .local/rate.exe
$env:NVENC_PROBE_FAIL = '1'
try { python tests/nvenc-rate/run.py $ffmpeg .local/rate.exe }
finally { Remove-Item Env:NVENC_PROBE_FAIL }
```

## ホストでの比較試験

NVIDIA に直結した画面を選び、Android でサブフレームと ABR を有効にする。
起動時の映像レートは 2 Mbps より大きくする。事前診断用セッションは対象外。
PowerShell で以下を実行する。既存サービスと同じポートを使う場合は同時起動できない。

```powershell
dotnet build windows-host
zig c++ -std=c++20 -O2 -I.local/nv-codec-headers/ffnvcodec windows-host/nvenc-subframe/main.cpp -ld3d11 -ldxgi -ldxguid -o windows-host/bin/Debug/net10.0-windows/PocketFitNvenc.exe
$env:POCKETFIT_NVENC_RATE_TEST = 'restart'
dotnet run --no-build --project windows-host -- <LAN-IP> $ffmpeg nvenc
# q で終了後、同じ入力映像・端末設定で再試験
$env:POCKETFIT_NVENC_RATE_TEST = 'dynamic'
dotnet run --no-build --project windows-host -- <LAN-IP> $ffmpeg nvenc
Remove-Item Env:POCKETFIT_NVENC_RATE_TEST
```

上記の `<LAN-IP>` は PC の LAN 側 IPv4 アドレスに置換する。設定は当該シェルの
子プロセスにのみ継承される。通常起動でも NVENC サブフレームの ABR はビットレートだけが
変わる場合に動的変更を使う。環境変数は固定スケジュールの比較試験にのみ必要。
検証中は解像度・FPS を固定し、映像を送信できた 2 秒区間を 3 回数えるごとに
開始時の Mbps と 2 Mbps を交互に指定する。restart は毎回プロセスを再生成する。
dynamic は PID ごとの共有メモリで指示し、フレーム出力・入力解除後に再設定する。
試作では平均・最大のみ更新し、resetEncoder と forceIDR は 0 のままとした。
非対応、失敗、500 ms の応答タイムアウト時は最新目標で既存の RequestCaptureRestart
を使い、以降は再起動方式を続ける。専用キャプチャ自体が終了して FFmpeg に
切り替わる場合は試験を打ち切り、通常の ABR に戻す。

ホストの `NVENC rate test` ログで PID、切替方式、実送信映像 Mbps、欠落、
キーフレーム要求数、終了時の 50 ms 以上の送信間隔を確認する。送信間隔は
全区間の集計で、表示停止とは異なる。Android の同時刻の PocketFitStream
セッション要約で表示停止・欠落・音声 underrun を比較する。
合成映像では同一 PID で 2 回の共有メモリ指示の成功応答と 180 枚の出力を確認した。
NVIDIA 側の DXGI 出力を有効にした後、実画面でも AV1 1080p60 で 150 枚を出力し、
40 枚目の後に 5 → 2 Mbps、95 枚目の後に 2 → 5 Mbps の成功応答を同一 PID で確認した。
ここまでは専用プロセス単体の試験。以下は実配信の結果。

## Android 実機試験（2026-12-13）

Pocket FIT Elite の既存アプリ v0.36 と開発用 Windows ホストを使用。
通常 Wi-Fi、AV1/UDP + XOR FEC、Opus 5 ms、AAudio/Fast、音声バッファ 35 ms。
2560×1440 の NVIDIA 直結画面を DXGI で取り込み、専用 NVENC で 1080p60 に固定。
FFmpeg testsrc2（960×540、60 枚）を全画面で反復表示し、330 Hz の連続音を再生した。
ロス・帯域制限の人工負荷は加えていない。試験当時のアプリの指定下限が 10 Mbps のため、
10 → 2 → 10 Mbps を約 6 秒ごとに繰り返した。各試行の変更は 9 回。
登録時の固定レート接続や自動再接続の短いセッションは集計から除外した。

Android の ABR 停止は変更通知後 3 秒以内の最初の 60 ms 以上の描画間隔。
平均と最大は停止を検出した場合のみ集計した。最後の通知から切断までは約 1 秒以内で、
観測窓が短い。全区間の 100 ms 以上の描画間隔と、PC の 50 ms 以上の送信間隔も併記する。
音声は Audio stopped の underruns で、聴感上の音切れ回数や継続時間は未測定。

| 試行順（端末で各 54 秒） | FPS | ABR 停止回数（平均 / 最大 ms） | 描画 ≥100 ms | 欠落 / KF 要求 | 音声 underruns | PC 送信 ≥50 ms |
| --- | ---: | ---: | ---: | ---: | ---: | ---: |
| 1 再起動 | 56.9 | 9（301 / 394） | 9 | 4 / 1 | 24 | 9 |
| 2 動的 | 59.6 | 1（79 / 79） | 0 | 0 / 0 | 13 | 0 |
| 3 動的 | 59.6 | 1（63 / 63） | 0 | 0 / 0 | 25 | 0 |
| 4 再起動 | 56.6 | 9（333 / 369） | 9 | 0 / 0 | 18 | 9 |

動的変更は各試行で単一 PID を維持し、合計 18 回すべて再設定に成功した。
ホストの送信映像量は各 6 秒区間の先頭 2 秒を除いた平均で、目標 10 / 2 Mbps に対し
再起動 8.76 / 1.94 Mbps、動的変更 8.60 / 1.97 Mbps。10 Mbps には届かないが
上下に追従した。送信量はアプリの映像データで、音声や UDP/FEC を含む回線使用量とは異なる。

この条件ではビットレートだけの変更に動的再設定を採用する価値がある。
動的変更で検出した 2 回の短い停止は PC の送信間隔が 50 ms 未満であり、
再設定が原因かは不明。欠落は再起動の 1 試行に集中し、音声は試行間のばらつきが大きい。
欠落や音切れへの効果を断定できない。実際の帯域推定、解像度・FPS 切替、
通常 FFmpeg 経路、AV1 以外についてはこの比較の対象外。

## 通常の FFmpeg 経路

通常の VideoCapture は FFmpeg 起動時の引数でレートを指定している。
[FFmpeg の NVENC 実装](https://ffmpeg.org/doxygen/trunk/nvenc_8c_source.html)
は AVCodecContext の bit_rate、rc_max_rate 等の変化を検出できる。
利用には実行中のコンテキストへ値を渡す仕組みが必要で、候補は libavcodec を
直接扱う子プロセスか、制御入力を追加した FFmpeg。今回の動的変更は
[NVENC API](https://docs.nvidia.com/video-technologies/video-codec-sdk/13.0/nvenc-video-encoder-api-prog-guide/index.html)
を直接呼び出した専用経路のみで確認した。
