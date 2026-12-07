# NVENC のサブフレーム読み出しを測る

RTX 5060 で H.264 サブフレーム読み出しの対応フラグと、最初のスライスから全スライスが揃うまでの時間を測ります。配信アプリを起動する必要はありません。入力は同じ合成映像に固定し、NVENC のサブフレーム読み出しをオン・オフして比較します。

## Windows でビルドする

NVIDIA ドライバー、Visual Studio の **C++ によるデスクトップ開発**、CMake、および Video Codec SDK 13.0 の `nvEncodeAPI.h` を用意します。CUDA Toolkit は不要です。CUDA と NVENC は NVIDIA ドライバーから読み込みます。

リポジトリのルートで実行します。`NVENC_INCLUDE_DIR` は `nvEncodeAPI.h` のあるディレクトリです。

```powershell
cmake -S tools/nvenc-subframe-probe -B .local/nvenc-subframe -A x64 -DNVENC_INCLUDE_DIR=C:/sdk/Video_Codec_SDK_13.0/Interface
cmake --build .local/nvenc-subframe --config Release
```

## 実行する

最初に GPU 名とサポートフラグを確認します。複数の NVIDIA GPU がある場合は `--gpu` で CUDA のデバイス番号を選びます。

```powershell
.\.local\nvenc-subframe\Release\nvenc_subframe_probe.exe --caps-only
```

`H.264 NV_ENC_CAPS_SUPPORT_SUBFRAME_READBACK=1` が表示されたら、普段使う配信条件で計測します。既定は 1080p／60 FPS／20 Mbps／4スライスです。通常モードとサブフレームモードをそれぞれ30フレーム暖機してから、指定フレーム数を計測します。

```powershell
.\.local\nvenc-subframe\Release\nvenc_subframe_probe.exe --width 1920 --height 1080 --fps 60 --mbps 20 --slices 4 --frames 240 > nvenc-subframe.csv
```

## 結果の読み方

- `first_slice_us` は NVENC にフレームを投入する直前から、最初の映像スライスを含む出力が読めるまでの時間です。
- `full_frame_us` は同じ基準から、そのフレームの全スライスを確認できるまでの時間です。
- `head_start_us` は両者の差です。標準エラーに、先に一部だけ読めたフレーム数、`head_start_us`・`full_frame_us` の p50／p95、実際のフレーム投入 FPS を表示します。`first_bytes` と `full_bytes` で読み出せたサイズも比較できます。

映像スライスは H.264 Annex B のヘッダーと `first_mb_in_slice` で識別します。SPS や PPS だけの出力は最初のスライスに数えません。フレームの時刻やスライス構成を確認できなかった場合はエラーを出します。フラグが `1` でも最初の読み出しで全スライスが揃うなら、その条件で先行送信できる時間は観測できていません。

この計測は CUDA 入力と合成映像を使い、NVENC への投入からユーザー空間のポーリングで観測できた時刻までを測ります。対応フラグもこの構成の値です。実際の画面キャプチャ、Wi-Fi 転送、Android の表示遅延は対象外です。`head_start_us` に安定した差が出た場合は、実配信で最後のスライスの受信時刻がどれだけ早まるかを次に測れます。
