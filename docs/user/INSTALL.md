# Pocket Fit Remote インストール手順

対象は Windows 11 x64 と KONKR Pocket Fit（または一般的な Android 9 以降のスマートフォン／タブレット＋Bluetooth／USB-C コントローラー）です。GitHub Releases などで用意した `PocketFitRemote-x64.msi`（または `PocketFitRemote.exe`）と `android-client-debug.apk` をそのまま持ち込んでインストールできます。配布ファイルが手元にない場合は [ソースからビルド](#ソースからビルド) を参照してください。

このブランチのソースは **Windows 1.3.22** と **Android 0.36** です。更新する場合も、Windows は MSI、Pocket Fit は APK を上書きインストールできます（APK は同じ署名が必要です）。

詳細調整は使用するビルドに応じて表示されます。Windows ホストと Android アプリを更新したら、[詳細調整](USER_GUIDE.md#詳細調整) と [配信ログと診断](USER_GUIDE.md#配信ログと診断) を参照してください。

## 1. Windows アプリを入れる

1. `PocketFitRemote-x64.msi` を実行し、スタートメニューから **Pocket Fit Remote** を開きます。MSI インストーラーは `Program Files\PocketFitRemote` へ配置し、UAC 確認画面・ロック画面の映像配信と操作に対応した Windows サービス（`PocketFitRemoteService`、`LocalSystem`）およびプライベートネットワークの同一サブネット限定のファイアウォール規則（TCP 47990・UDP 47991・UDP 47992）を自動構成します。ポータブルで使う場合は `PocketFitRemote.exe` を直接起動し、**セットアップ** タブの **UAC・ロック画面 → サービスを有効化** からサービス導入することもできます。どちらの配布版にも .NET ランタイムが含まれます。
2. 上部ヘッダーが **待ち受けを停止** になっている場合は先に停止し、**セットアップ** タブの **FFmpeg → セットアップ** で FFmpeg を導入します。続いて **配信・入力設定** タブで **画面と音声の配信** をオンにします。サービスを有効にせずポータブル版を使う場合は、**セットアップ** タブの **参照…** で既存の `ffmpeg.exe` も選べます。既存の FFmpeg には `gdigrab` と選択する H.264 エンコーダーが必要です。 [FFmpeg の Windows ビルド](https://ffmpeg.org/download.html#build-windows)
3. **配信・入力設定** タブの **PCのIPv4** で **自動（同じLANのIPv4）** を選び、上部ヘッダーの **待ち受けを開始** を押します。ステータスが **待ち受け中** になれば準備完了です。配信に Bluetooth 入力を組み合わせる場合は、RFCOMM を使う PC で **Bluetooth入力（RFCOMM）** もオンにしてから待ち受けを開始します。

AV1 を使う場合は **NVIDIA NVENC**、HEVC を使う場合は **NVIDIA NVENC / AMD AMF / Intel Quick Sync** を Windows の **エンコーダー** で選び、Pocket Fit 側で **映像コーデック**（既定は AV1 優先、非対応時は HEVC → H.264 へ自動フォールバック）を設定します。Opus 音声圧縮・Wi-Fi UDP 転送（FEC 補正）・自動ビットレート・コントローラー振動も Pocket Fit 側で設定できます。 [画質設定の手順](USER_GUIDE.md#配信の画質を設定する)

エンコーダーは PC に搭載された GPU（NVIDIA / AMD / Intel）を自動検出し、利用できない GPU エンコーダーは選択肢に表示されません（AMD のみの PC では `NVIDIA NVENC` は非表示になり、既定で `AMD AMF` が選択されます）。負荷が高い順は **CPU（CPU 使用率・発熱が最大） ＞ AMD AMF / Intel Quick Sync（GPU 専用回路だが画面コピー負荷あり・H.264 / HEVC） ＞ NVIDIA NVENC（専用回路＋等倍時ゼロコピーで最軽負荷・AV1/HEVC/H.264 対応）** です。なお、Opus 音声圧縮・Wi-Fi UDP 転送（FEC 補正）・Xbox 360 振動・Windows サービス（UAC/ロック画面）は GPU ベンダーを問わず利用できます。

設定画面を閉じると通知領域に常駐します。次回以降もサインイン時に起動する場合は **Windowsにサインインしたとき自動起動** をオンにします。

MSI 版を更新する場合は、通知領域から **終了** を選び、新しい `PocketFitRemote-x64.msi` を実行します。更新後はスタートメニューからアプリを開きます。

## 2. Pocket Fit に APK を入れる

### 端末上で直接インストールする（ADB 不要）

GitHub Releases や他 PC でビルド済みの `android-client-debug.apk`（約 0.5 MB）をそのまま Pocket Fit（または一般的な Android 端末）へダウンロードまたはコピーし、ファイルマネージャー等からタップするだけでインストールできます（Android 側の開発環境や PC とのケーブル接続は不要です）。初回のみ確認が表示された場合は、APK を開いたアプリに「不明なアプリのインストール」を許可します。

> 同じ PC でビルドした APK 同士であればそのまま上書き更新できます。別の PC で新規ビルドした `debug.apk` は署名鍵が異なるため、上書き時に競合エラーが出た場合は一度アプリをアンインストールしてからインストールしてください。

### PC から ADB でインストールする場合

下記の ADB をセットアップし、APK を置いたディレクトリで実行します。

```powershell
& "$env:LOCALAPPDATA\PocketFitRemote\platform-tools\adb.exe" devices -l
& "$env:LOCALAPPDATA\PocketFitRemote\platform-tools\adb.exe" install -r .\android-client-debug.apk
```

コマンドは下記の `%LOCALAPPDATA%\PocketFitRemote\platform-tools` に ADB を展開した場合の例です。既存の SDK を使う場合は、その `adb.exe` のパスに置き換えます。複数端末が表示される場合は `install` の前に `-s <端末シリアル>` を指定します。`Success` が出たら Pocket Fit で **Pocket Fit Remote** を開きます。

## 3. 使う接続方式を準備する

### USB-C 直接接続と ADB

1. Windows に Android SDK Platform-Tools を用意します。単体の ZIP を使う場合は、`adb.exe` と付属 DLL が `%LOCALAPPDATA%\PocketFitRemote\platform-tools\` に入るよう、`platform-tools` フォルダーごと展開します。標準の Android SDK（`%LOCALAPPDATA%\Android\Sdk\platform-tools`）、`ANDROID_HOME`／`ANDROID_SDK_ROOT` 配下、または `PATH` 上の ADB も使えます。 [Android SDK Platform-Tools のダウンロード](https://developer.android.com/tools/releases/platform-tools)
2. Pocket Fit の **開発者向けオプション → USBデバッグ** をオンにします。データ通信対応の USB-C ケーブルで PC につなぎ、Pocket Fit のロックを解除して USB デバッグを許可します。上の `devices -l` コマンドで対象端末が `device` と表示されることを確認します。端末が出ない場合は、ケーブルと Windows の ADB 用 USB ドライバーを確認します。 [Android 実機接続の公式手順](https://developer.android.com/studio/run/device)
3. Windows の配信待ち受けを開始します。ADB を後から導入した場合は待ち受けを停止して再開します。ホストが `adb reverse` で TCP 47990 のトンネルを確立し、**USB-C 準備完了（1台）** と表示されたら、Pocket Fit の **PC配信 → USB接続** を押します。初回は両画面の 4 桁の確認コードを照合して Windows 側で **承認して登録** を押します。

直接接続では USB テザリングの設定を省略できます。配信中に **USB-C 入力** が表示されると物理入力も USB 経由になります。現在の Windows 設定画面から配信待ち受けを始めるには、PC にプライベート IPv4 が付いたネットワークインターフェースが 1 つ必要です。PC を LAN から切り離して試す開発者は、[コンソールホスト](../../README.md#開発用の起動) の IPv4 に `127.0.0.1` を指定できます。

### LAN、モバイルホットスポット、USB テザリング

家庭内 LAN を使う場合は Windows と Pocket Fit を同じ LAN につなぎます。USB テザリングを使う場合は Pocket Fit 側で有効にし、Windows にネットワークアダプターが出ることを確認します。Pocket Fit の **PC配信** で検出された PC を選ぶか、その接続に対応する PC 側の IPv4 を入力し、**通常Wi-Fi** を押します。初回は Windows で承認します。

PC のホットスポットを使う場合は、Windows の **設定 → ネットワークとインターネット → モバイル ホットスポット** で SSID とパスワードを設定します。トレイアプリで **画面と音声の配信** をオンにし、**PCのIPv4 → 自動（同じLANのIPv4）** を選びます。**配信の待ち受けに合わせてモバイル ホットスポットを起動する** をオンにすると、待ち受けに合わせてトレイアプリがホットスポットを起動します。待ち受け中にもこの設定を切り替えられます。有効な間は約 15 秒間隔で状態を確認し、省電力で停止していたら起動を試みます。設定をオフにするか、**待ち受けを停止** または通知領域の **終了** を選ぶと、アプリが起動したホットスポットを停止します。手動で起動・停止する場合は Windows のモバイルホットスポット設定を使います。

Windows サービス（`PocketFitRemoteService`）による配信待ち受け中は、稼働中のホットスポット側のローカルアドレスとサブネットを使って、受信規則（TCP 47990・UDP 47991・UDP 47992）を自動で追加・削除します。Pocket Fit では **ホットスポット** または **2回線 UDP×2** を選びます。Wi-Fi の同時接続に対応していない端末は、Android の Wi-Fi 設定から PC の SSID に接続し、**PCを探す → 対象 PC → ホットスポット** の順に進みます。 [Wi-Fi 接続手順](USER_GUIDE.md#wi-fi-とその他のネットワーク接続)

### 仮想 Xbox 360・USB マウス・USB キーボード

USB-C 直接接続、LAN 配信経由の入力、RFCOMM で Windows に仮想 Xbox 360 や仮想 USB マウス・キーボードを作る場合に使います。

1. Windows の **セットアップ** タブにある **仮想Xbox 360 → VIIPER取得** を押します。ホストが VIIPER v0.9.0 をダウンロードし、SHA-256 を検証して配置します。
2. **usbip-win2入手** で配布ページを開き、署名済みの `USBip-0.9.8.1-x64.exe` を実行します。コンポーネント選択では **Main Files** と **Client** を入れます。インストール後は Windows を再起動します。 [usbip-win2 の公式リリース](https://github.com/vadimgrn/usbip-win2/releases)
3. Windows アプリの **準備完了（VIIPER + usbip-win2）** を確認し、Pocket Fit から接続します。Windows の `joy.cpl` で仮想 Xbox 360 コントローラーを確認できます。

既存の ViGEmBus は、VIIPER を使えない環境で Xbox 360 コントローラーの代替に使われます。仮想 USB マウス・キーボードの作成には VIIPER と usbip-win2 が必要です。ドライバー未導入でも、ホスト経由の通常のデスクトップでマウス・キー操作を試せます。Bluetooth HID を選ぶ場合は OS ペアリングで接続できます。 [ViGEmBus の公式リリース](https://github.com/nefarius/ViGEmBus/releases) [Bluetooth HID の手順](USER_GUIDE.md#bluetooth-hid-で使う)

## ソースからビルド

### Windows の EXE と MSI

Windows 11 x64 に .NET 10 SDK を用意し、リポジトリのルートで実行します。初回はスクリプトが WiX 4.0.6 を取得し、NuGet パッケージを復元します。 [Microsoft .NET 10 SDK](https://dotnet.microsoft.com/en-us/download/dotnet/10.0)

```powershell
.\windows-tray\Build-Release.ps1
```

PowerShell の実行ポリシーでブロックされた場合は、ビルド用に起動する PowerShell プロセスに実行ポリシーを指定します。

```powershell
powershell.exe -NoProfile -ExecutionPolicy Bypass -File .\windows-tray\Build-Release.ps1
```

`.local\PocketFitRemote-Release\` に `PocketFitRemote.exe` と `PocketFitRemote-x64.msi` が生成されます。

#### サブフレーム転送を含める

Zig と NVIDIA Video Codec SDK 13.x の `nvEncodeAPI.h` を用意し、ヘッダーのあるディレクトリを渡してビルドします。次はヘッダーを `C:\sdk\Video_Codec_SDK\Interface` に置いた場合の例です。

```powershell
powershell.exe -NoProfile -ExecutionPolicy Bypass -File .\windows-tray\Build-Release.ps1 -NvencIncludeDir 'C:\sdk\Video_Codec_SDK\Interface'
```

`zig` が PATH にない場合は `-Zig <zig.exe のパス>` を指定します。`.local\PocketFitRemote-Subframe-Release\` に、ヘルパー（H.264 / HEVC / AV1 サブフレーム＋DXGI カーソル合成対応）を含む MSI とポータブル版が生成されます。ポータブル版では `PocketFitRemote.exe` と `PocketFitNvenc.exe` を同じディレクトリに置きます。 [サブフレーム転送の設定](USER_GUIDE.md#サブフレーム転送を試す)

### Android の APK

JDK 17 と Android SDK Platform 35 を用意し、`JAVA_HOME` を JDK に、`ANDROID_HOME` または `local.properties` の `sdk.dir` を Android SDK に設定します。リポジトリのルートで実行します。 [Android SDK Manager](https://developer.android.com/studio/intro/update#sdk-manager)

```powershell
.\gradlew.bat :android-client:assembleDebug
```

macOS または Linux では、リポジトリのルートで次を実行します。

```sh
./gradlew :android-client:assembleDebug
```

`android-client/build/outputs/apk/debug/android-client-debug.apk` が生成されます。インストール時は [APK の手順](#2-pocket-fit-に-apk-を入れる) のパスをこのファイルに置き換えます。
