# 映像・音声（Windows 送信側）設計

「なぜそうなっているか」と、過去に起きた問題の記録です。構成の説明は [ARCHITECTURE.md](ARCHITECTURE.md) を参照してください。性能の実測値は含めていません。

## 1. 映像キャプチャとエンコード

- **キャプチャ**: FFmpeg の `gdigrab` を 60 fps で動かすと、Windows 11 のハードウェアカーソルや DWM と競合し、マウスカーソルがちらつきます。そのため、DXGI Desktop Duplication（`ddagrab`）を優先します。初回のフレームが得られない環境（RDP など）では、`gdigrab` へ自動でフォールバックします。
- **ディスプレイの検出**: デュアル GPU・デュアルモニターの環境では、`DxgiDisplay` が `(adapterIndex, outputIndex)` を列挙して、配信の対象を決めます。配信中の監視には `EnumDisplaySettingsExW` による軽量な取得を使い、DXGI ファクトリーの再生成や全 GPU の列挙は避けます。
- **マルチモニター**: 配信するモニターは Android からも選べ、配信中に切り替えられます。タッチ座標は、`VirtualDesktopBounds()` と `MOUSEEVENTF_VIRTUALDESK` で、選んだモニターの領域に合わせて変換します。
- **低遅延の要点**:
  - 次フレームの AUD を待つのをやめ、FLV を即時にフレーム単位で送出して（`-flvflags no_duration_filesize -flush_packets 1`）、`ReadFlvFrames()` で読みます。
  - 等倍かつ NVIDIA では、`ddagrab` から NVENC へ、D3D11 の VRAM のまま渡します（ゼロコピー）。縮小するときも、BGRA / NV12 を直接入力して、CPU での YUV 変換を省きます。CUDA シェーダーは、3D ゲームと競合するため使いません。
  - `-rc cbr -rc-lookahead 0 -forced-idr 1` を使い、VBV は約 2 フレーム、送信キューは浅く保ちます。
  - 1 つの書き込みにヘッダとペイロードをまとめ、TLS レコード数とシステムコールを減らします。
- **コーデック**: AV1 → HEVC → H.264 の順に、ホストの GPU エンコーダーと Android のハードウェアデコーダーの組み合わせで、自動的に選び、フォールバックします。ネゴシエーションのトークンは、旧ホスト・旧クライアントとの互換を保ちます。HEVC は NVENC / AMF / QSV に対応（`hevc_nvenc` / `hevc_amf` / `hevc_qsv`）します。AV1 は NVENC のみです。
- **キーフレーム間隔**: 既定は 1 秒（`-g` は FPS と同じ値）。`service-settings.json` の `keyframe_interval_ms`（250〜4000 ms、既定 1000）で変更できます。短くするとキーフレームが増えて欠落からの復旧は速くなりますが、Iフレームの割合が増えて平均画質は下がります。サブフレーム転送（NVENC ヘルパー）にも同じ間隔が `--gop-frames` で渡ります。
- **自動ビットレート**: Windows 側の送信待ちと Android 側の到着状況から、目標を下げ、安定したら設定した上限まで徐々に戻します。帯域不足と描画 FPS の低下を区別し、混雑を繰り返した場合は、復帰までの待ち時間を延ばします。ビットレートを変えるときは、同じ接続のまま FFmpeg を開き直します。
- **エンコーダーの GPU 選択**: 搭載していない GPU のエンコーダーは、選択肢から外します。

## 2. 音声

- 映像と音声には、独立した送信キューがあります。映像のキューが埋まっていても、音声は受け付けます。
- 低遅延の要点は次のとおりです。
  - WASAPI ループバックは、イベント同期、MMCSS（Pro Audio）、小さなバッファで使います（非対応のデバイスでは自動的に緩めます）。
  - UDP 音声は、映像のバースト送信を待たず、キャプチャのコールバックから直接送ります。
- 配信中に PC のスピーカーから音を出さないために、仮想再生デバイスを検出して、既定の再生先を一時的に切り替え、終了時に復元します。検出できたときは、既定で有効です。

## 3. 接続・USB

- **USB-C 配信**: `UsbAdbBridge` が、待ち受け中に `adb.exe` で USB 端末を監視し、接続のたびに `adb reverse tcp:47990 tcp:47990` を適用します。
- **同時待ち受け**: 「PC の IPv4: 自動」のときは、全ローカルインターフェースと `127.0.0.1` で同時に待ち受け、サブネットが一致するもので応答します。そのため、Wi-Fi、USB-C、USB テザリング、ホットスポットを、切り替えずに併用できます。登録済み PC の証明書なら、USB-C でも初回の承認は不要です。
- 標準の運用は家庭内の 5 GHz LAN です。PC のモバイルホットスポットは、ルーターがないときの予備です。

## 4. Windows サービス化の実装上の注意

- データとツールは `%ProgramData%\PocketFitRemote` に集約し、書き込みは `SYSTEM` と `Administrators` に限ります。任意のパスの実行ファイルは拒否します（`IsTrustedSystemBinary`）。
- `Default` ↔ `Winlogon` のデスクトップ切替では、接続を切らず、`CreateProcessW(lpDesktop)` で FFmpeg を再起動します。`SendInput` は専用スレッドで、`OpenInputDesktop` と `SetThreadDesktop` により、入力デスクトップへ追従します。ロック画面中は、登録済みの端末だけを許可します。
- 名前付きパイプの SDDL に、不要な `S:`（SACL）を含めると、`LocalSystem` でパイプの作成が失敗します。
- `tray.json` で指定したカスタムの `ffmpeg.exe` は、`ProgramData\PocketFitRemote\tools\ffmpeg` へ移行します。
- サービスとして動かしても、ファイアウォールの規則は、プライベートプロファイルの `LocalSubnet` だけに限ります。

## 5. 互換性の方針

- `PFR2` のハンドシェイクと `READY` の応答は、任意のトークンで拡張し、旧ホスト・旧クライアントとは、自動で旧方式へフォールバックします。
