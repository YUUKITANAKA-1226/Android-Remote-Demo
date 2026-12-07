# Wi-Fi の同時受信と映像の測定

## 小さな UDP データで2経路を確認する

1. Windows PC を自宅ルーターにつなぎ、モバイル ホットスポットも起動します。`ipconfig` で PC の自宅 LAN 側 IPv4 とホットスポット側 IPv4 を確認します。2つのネットワークは別のサブネットを使います。
2. PC で Python 3 を使い、リポジトリのルートから別々のターミナルで次を実行します。Windows ファイアウォールの確認が出る場合は、検証に使うプライベートネットワークで UDP 47993 を許可します。

   ```powershell
   py -3 tools/wifi_probe.py <PCの自宅LAN側IPv4>
   py -3 tools/wifi_probe.py <PCのホットスポット側IPv4>
   ```

3. Pocket Fit を自宅 Wi-Fi に接続し、デバッグ APK をインストールします。ランチャーの **Pocket Fit Wi-Fi Probe** を開き、2つの IPv4 とホットスポットの SSID・WPA2 パスワードを入力します。
4. **2経路の受信を測定** を押し、Android の接続確認を承認します。約20秒間、PC から各経路で10パケット/秒を受信します。
5. 画面で両経路の受信数を確認し、時刻を比較する場合は `adb logcat -d -s PocketFitWifiProbe:I` を保存します。行の形式は `経路,連番,端末の経過ミリ秒` です。`router` と `hotspot` の行が同じ時間帯に継続して現れれば、同時受信を確認できます。

## 配信のカクつきと受信ログを比較する

1. `adb shell setprop log.tag.PocketFitWifiTrace DEBUG` を実行してから配信を開始します。
2. 同じゲーム場面を、ルーター経由と PC ホットスポット単独で再生します。解像度、FPS、コーデック、固定ビットレートは同じにします。
3. `adb logcat -d -s PocketFitWifiTrace:D` とアプリの配信ログを保存します。`input_gap` と `render_gap` は50 ms以上の間隔、`incomplete_frame` は一部欠けたフレーム、`whole_frame_gap` は組み立て開始に至らなかった連続フレーム、`late_data` はより新しいフレームの処理後に届いたデータ、`fec_total` は補正した断片の累計です。各行の先頭は端末の経過ミリ秒です。
4. 測定後は `adb shell setprop log.tag.PocketFitWifiTrace INFO` で詳細ログを戻します。
