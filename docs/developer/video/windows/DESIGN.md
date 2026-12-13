# 映像・音声（Windows 送信側）設計

「なぜそうなっているか」と、過去に起きた問題の記録です。構成の説明は [ARCHITECTURE.md](ARCHITECTURE.md) を参照してください。性能の実測値は含めていません。

## 1. 映像キャプチャとエンコード

- **キャプチャ**: FFmpeg の `gdigrab` を 60 fps で動かすと、Windows 11 のハードウェアカーソルや DWM と競合し、マウスカーソルがちらつきます。そのため、DXGI Desktop Duplication（`ddagrab`）を優先します。初回のフレームが得られない環境（RDP など）では、`gdigrab` へ自動でフォールバックします。
- **ディスプレイの検出**: デュアル GPU・デュアルモニターの環境では、`DxgiDisplay` が `(adapterIndex, outputIndex)` を列挙して、配信の対象を決めます。配信中の監視には `EnumDisplaySettingsExW` による軽量な取得を使い、DXGI ファクトリーの再生成や全 GPU の列挙は避けます。
- **マルチモニター**: 配信するモニターは Android からも選べ、配信中に切り替えられます。タッチ座標は、`VirtualDesktopBounds()` と `MOUSEEVENTF_VIRTUALDESK` で、選んだモニターの領域に合わせて変換します。
- **低遅延の要点**:
  - 次フレームの AUD を待つのをやめ、FLV を即時にフレーム単位で送出して（`-flvflags no_duration_filesize -flush_packets 1`）、`ReadFlvFrames()` で読みます。
  - 等倍かつ NVIDIA では、`ddagrab` から NVENC へ、D3D11 の VRAM のまま渡します（ゼロコピー）。縮小するときも、まず GPU ベンダー別の GPU スケールフィルター（NVIDIA: `scale_d3d11`、Intel: `vpp_qsv`、AMD: `vpp_amf`）で VRAM 上のまま縮小・NV12 化し、非対応・失敗時のみ CPU ダウンロード＋`fast_bilinear` スケールへフォールバックします。CUDA シェーダーは、3D ゲームと競合するため使いません。
  - エンコーダーごとに低遅延設定を使います。NVENC は `-preset p1 -tune ull -zerolatency 1 -delay 0 -rc cbr -rc-lookahead 0 -forced-idr 1`、AMF は `-usage ultralowlatency -rc cbr`、QSV は `-preset veryfast -async_depth 1 -look_ahead 0`、CPU は `-preset ultrafast -tune zerolatency` を使い、通常時の VBV は約 2 フレーム、送信キューは浅く保ちます。`vbvbig` 要求時は VBV を約 0.5 秒に拡大し、AMD AMF（ABR 無効時）では約 1 秒ごとの GOP 周期ちらつき対策として CQP（`-rc cqp -qp_i 28 -qp_p 28`）に切り替えます（VBV 拡大や VBR では改善しなかったため）。
  - FFmpeg 経路では、1 リフレッシュ内に複数フレームがバースト提出されるのを抑えつつ遅延後の追いつき余地を残すため、`FfmpegFramePacer` と高精度タイマー（`HighResolutionTimer`、`CreateWaitableTimerExW`）で最小提出間隔 `0.6 / fps` にペーシングします。
  - 1 つの書き込みにヘッダとペイロードをまとめ、TLS レコード数とシステムコールを減らします。
- **NVENC サブフレーム転送**: H.264 / HEVC は 4 スライス、AV1 は 1×4 タイルで圧縮して読み出せた断片から送出します。DXGI のハードウェアカーソルは D3D11 ピクセルシェーダーで直接フレームへ合成します。`--event-capture`（固定レート時のみ）では周期の 85% ガードの後に `AcquireNextFrame(16)` で画面更新を待ち、描画完了との位相ずれを抑えます。
- **単一モニターの自動 1080p 切替**: 非 16:9 の単一モニターで `Auto1080pSingleMonitor` が有効な場合、1080p 要求時のみ `DxgiDisplay.TryUse1080p`（事前に `CdsTest` で検証）で一時的に 1920×1080 へ切り替え、終了時に復元します。
- **コーデック**: AV1 → HEVC → H.264 の順に、ホストの GPU エンコーダーと Android のハードウェアデコーダーの組み合わせで、自動的に選び、フォールバックします。ネゴシエーションのトークンは、旧ホスト・旧クライアントとの互換を保ちます。HEVC は NVENC / AMF / QSV に対応（`hevc_nvenc` / `hevc_amf` / `hevc_qsv`）します。AV1 は NVENC のみです。
- **キーフレーム間隔**: 既定は 1 秒（`-g` は FPS と同じ値）。`service-settings.json` の `keyframe_interval_ms`（250〜4000 ms、既定 1000）で変更できます。短くするとキーフレームが増えて欠落からの復旧は速くなりますが、Iフレームの割合が増えて平均画質は下がります。サブフレーム転送（NVENC ヘルパー）にも同じ間隔が `--gop-frames` で渡ります。
- **自動ビットレート**: Windows 側の送信待ちと Android 側の到着状況から、目標を下げ、安定したら設定した上限まで徐々に戻します。帯域不足と描画 FPS の低下を区別し、混雑を繰り返した場合は、復帰までの待ち時間を延ばします。NVENC サブフレーム配信中かつティア変更を伴わない場合は、共有メモリ経由で `NvEncReconfigureEncoder` を呼び、プロセスを再起動せずにフレーム境界で動的変更します（VBV 維持・強制 IDR なし）。FFmpeg 経路、ティア変更時、または動的変更が非対応・失敗・500 ms タイムアウトした場合のみ、同じ接続のままキャプチャプロセスを開き直します。
- **エンコーダーの GPU 選択**: 搭載していない GPU のエンコーダーは、選択肢から外します。

## 2. 音声

- 音声の所有権を `SessionAudio` に分離し、映像と音声で独立した送信キューを持ちます。映像のキューが埋まっていても、音声は受け付けます。
- 低遅延の要点は次のとおりです。
  - WASAPI ループバックは、イベント同期、MMCSS（Pro Audio）、小さなバッファ（Opus 5 ms / PCM 時は 5 ms、Opus 10 ms 互換時は 10 ms）で使います（非対応のデバイスでは自動的に緩めます）。
  - 既定は Opus 5 ms（旧互換 10 ms）。非 Opus 時は 5 ms（960 B）単位の `PcmAudioFramer` + `udppcm` で 1 UDP データグラムに収めて直接送出します。
  - UDP 音声は、映像のバースト送信を待たず、キャプチャのコールバックから直接送ります。
- 配信中に PC のスピーカーから音を出さないために、仮想再生デバイスを検出して、既定の再生先を一時的に切り替え、終了時に復元します。検出できたときは、既定で有効です。

## 3. 接続・USB

- **USB-C 配信**: `UsbAdbBridge` が、待ち受け中に `adb.exe` で USB 端末を監視し、接続のたびに `adb reverse tcp:47990 tcp:47990` を適用します。ワイヤレス ADB は同一端末の `adb reverse` テーブルを共有して USB トランスポートを黙って上書きするため、`:` や `._adb` を含むシリアルと `emulator-` を除外して USB 端末だけを対象にします。
- **TCP 送信バッファ**: Wi-Fi の TCP フォールバック時は bufferbloat を抑えるため `SendBufferSize` を 256 KB に抑え、USB-C（loopback）では 50 Mbps バーストを許容するため 512 KB を使います。
- **同時待ち受け**: 「PC の IPv4: 自動」のときは、全ローカルインターフェースと `127.0.0.1` で同時に待ち受け、サブネットが一致するもので応答します。そのため、Wi-Fi、USB-C、USB テザリング、ホットスポットを、切り替えずに併用できます。登録済み PC の証明書なら、USB-C でも初回の承認は不要です。
- 標準の運用は家庭内の 5 GHz LAN です。PC のモバイルホットスポットは、ルーターがないときの予備です。

## 4. Windows サービス化の実装上の注意

- データとツールは `%ProgramData%\PocketFitRemote` に集約し、書き込みは `SYSTEM` と `Administrators` に限ります。任意のパスの実行ファイルは拒否します（`IsTrustedSystemBinary`）。
- `Default` ↔ `Winlogon` のデスクトップ切替では、接続を切らず、`CreateProcessW(lpDesktop)` で FFmpeg を再起動します。`SendInput` は専用スレッドで、`OpenInputDesktop` と `SetThreadDesktop` により、入力デスクトップへ追従します。ロック画面中は、登録済みの端末だけを許可します。
- 名前付きパイプの SDDL に、不要な `S:`（SACL）を含めると、`LocalSystem` でパイプの作成が失敗します。
- `tray.json` で指定したカスタムの `ffmpeg.exe` は、`ProgramData\PocketFitRemote\tools\ffmpeg` へ移行します。
- サービスとして動かしても、常設の LAN ファイアウォール規則はプライベートプロファイルの `LocalSubnet` だけに限ります。モバイルホットスポット稼働中かつ映像待ち受け中のみ、Public プロファイル・無線・ホットスポットのローカル IP とサブネットに限定した一時規則を動的に追加し、停止・終了時に削除します。

## 5. 互換性の方針

- `PFR2` のハンドシェイクと `READY` の応答は、任意のトークンで拡張し、旧ホスト・旧クライアントとは、自動で旧方式へフォールバックします。
