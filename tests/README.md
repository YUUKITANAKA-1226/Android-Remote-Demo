# 通信と描画の回帰試験

リポジトリ直下で実行する。Android 側は JAVA_HOME に JDK 17 を指定する。

```powershell
dotnet run --project tests/StreamChecks
powershell.exe -NoProfile -ExecutionPolicy Bypass -File tests/Run-AndroidChecks.ps1
```

描画試験には ANDROID_HOME、SDK Platform 35、Build Tools 36.0.0、libx264 対応の FFmpeg が必要。assembleDebug で生成した APK を対象のエミュレーターにインストールし、以下の端末番号を実際の番号に合わせる。

```powershell
powershell.exe -NoProfile -ExecutionPolicy Bypass -File tests/Run-AndroidChecks.ps1 -Emulator emulator-5578
```

エミュレーターでは MediaOfferCheck が旧形式の接続、コーデックの代替、UDP 鍵、Bluetooth アドレス、オプションを外して再接続する順序を検証する。Windows 側の StreamChecks では READY の文字列と音声が利用できない場合の応答を確認する。通信形式を変更するときは両方を実行する。

続いて DisplayCheck が合成映像で拡大と補間を確認し、H.264 の欠落後に表示が次の IDR まで保持されるかを調べる。実回線のパケット損失試験は別途行う。

詳細計測時は Windows ホスト起動前に環境変数 POCKETFIT_FRAME_TRACE=1 を設定し、Android では adb shell setprop log.tag.PocketFitWifiTrace DEBUG を指定する。試験後は設定を戻す。

PC の取得から Android の実表示までをフレームごとに照合する手順と 3 経路の比較結果は [#41 の計測記録](frame-pipeline-41.md) を参照。

USB の映像キューと音声の比較は [#43 の記録](usb-queue-43.md)、物理 A ボタンから実表示までの LAN 計測は [#42 の手順と結果](pad-latency-42.md) を参照。

USB 音声の受信間隔と TCP 即時応答の検証は [#44 の記録](usb-audio-44.md) を参照。

有線での接続方式の違いは [USB 直結 TCP と USB テザリング UDP の実機比較](usb-tether-comparison.md) を参照。
PocketFitGL の lateBeforeSwap は描画直前の期限切れによる除外数、lateAfterSwap は描画依頼後に期限を過ぎた回数。100 ms は Android のデコードキュー投入から判定し、画面の発光時刻や通信を含む総遅延を保証しない。
