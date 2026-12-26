# A5で診断と配信の差を調べる（#62）

診断は均等送信、映像はフレームまたは断片単位でデータとFECを送る。さらにIPv4（オプションなし）では診断が 1200+32+28=1260 B、最大映像が 1280+15+32+28=1355 B。経路のMTUが1280なら後者だけが超える。実際に分割・欠落するかは未確認。Windowsで Get-NetIPInterface -AddressFamily IPv4 | Format-Table InterfaceAlias,NlMtu を記録する。MTUの変更は不要。

## Muse向け
リポジトリ直下、Windows .NET 10 SDKで実施。各コマンドが失敗したらそこで止める。

~~~powershell
git fetch origin feature/a5-udp-lab
git worktree add --detach ..\a5-udp-lab FETCH_HEAD
cd ..\a5-udp-lab
git rev-parse HEAD
dotnet run --project tests/StreamChecks -c Release
powershell.exe -NoProfile -ExecutionPolicy Bypass -File .\windows-tray\Build-Release.ps1
~~~

A5用なのでNVENC SDK指定不要。成果物は .local\PocketFitRemote-Release 内のEXEとMSI。Set-UdpLab.ps1も添付。ビルドのみ。インストール、サービスの停止・再起動は行わない。配布時は元の版を手元に残す。

## テスト担当向け
実験版導入後、管理者PowerShellで実際に稼働するホストEXEのパスを指定。設定はそのディレクトリに残る。切断中に切替。次の接続から有効。Androidは既存の詳細診断版を使う。

~~~powershell
$exe = Read-Host 'PocketFitRemote.exe full path'
.\windows-tray\Set-UdpLab.ps1 -HostExe $exe -Mode Large
~~~

モード名を下表の通り変更する。100.64.0.0/10 の接続のみ対象。フラグなし、複数、範囲外はOff。worker.log の UDP lab= を毎回確認。通常に戻すには -Mode Off を実行して再接続。

|モード|回線診断の平文と送信方法|実配信|
|---|---|---|
|Off|1200 B 均等|従来|
|Large|1295 B 均等|従来|
|Burst|1200 B 60Hzごとにまとめる|従来|
|LargeBurst|1295 B 60Hzごとにまとめる|従来|
|Spread|通常|単一路の4パケット以上の映像単位で既存ペーシングを置換。1パケット約80µs間隔、単位ごとの待機目標は最大3ms。処理時間やOS待ち込みの上限ではない|

1. 同じ場所、同じA5で「回線診断のみ」。Off → Large → Burst → LargeBurst → Off。通信量は標準9段階で1回約24 MB＋ヘッダー等。平文の目標速度を揃え、実送信数と受信数、連続欠落、RTT、途中中断を比較。大きい時だけ悪化すればサイズ依存、まとめ送りだけなら瞬間負荷を疑う。両方でだけ悪い場合もある。経路や時刻の変動に注意。
2. Androidは1200 B固定で速度を計算するのでLarge系の実効表示は約7%過小。推定送信数の段階は比較対象外。Burst系の約17msの間隔は意図したもの。ジッター・推奨設定を採用しない。実映像の可変サイズやKF、FECは模擬しない。
3. 実配信はA5で成功歴のあるH.264、単一路、固定ビットレート、同じ動きで Off → Spread → Off 各30秒。まず720p30・5Mbps。安定すれば1080p60・15Mbps。UDP番号飛び、組立未完、KF待ち破棄、100ms超停止、音切れ、ホストCPU、UDP Spreadの平均書込時間を比較。SpinWaitによるCPU負荷、遅延増加、逆効果があればOff。HEVC起動失敗やABRの影響は別に切り分ける。
