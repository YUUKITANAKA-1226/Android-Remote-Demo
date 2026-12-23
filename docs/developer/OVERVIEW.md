# 設計方針（概要）

Pocket Fit Remote が何を目指し、どういう方針で作られているかをまとめます。現在の構成と設計判断は [README](README.md) の表から、通信は [protocol](protocol/ARCHITECTURE.md)、使い方は [README](../../README.md) を参照してください。

## 1. 目的

KONKR Pocket Fit のような画面付きの Android コントローラーを、Windows 11 PC の画面付きリモートコントローラーとして使えるようにします。映像・音声の低遅延配信と、コントローラー・マウス・キーボード・タッチによる PC 操作を、1 つのアプリで扱います。一般的な Android 9 以降の端末と Bluetooth／USB-C コントローラーの組み合わせも対象です。

## 2. 設計原則

- **ホストとクライアント**: PC 側を「ホスト」、Android 側を「クライアント」と呼びます。Bluetooth の役割（ホスト／デバイス）とは区別します。
- **映像と入力を分ける**: 映像・音声の配信経路と、物理入力の経路は独立させます。配信が止まっても、Bluetooth 入力は維持できます。
- **経路は共通の IP 通信層で扱う**: 家庭内 LAN、PC のホットスポット、USB テザリング、USB-C（`adb reverse`）は、同じ配信プロトコルで扱います。経路ごとの専用実装は作りません。
- **段階的に自動化する**: 手動設定から始め、自動検出、PIN なしの確認コード、USB-C の自動ブリッジ、ホットスポット情報の同期などを追加してきました。
- **ゲームの互換性を優先する**: ゲーム側に入力設定を求めない方針です。XInput が必要なゲーム向けに、VIIPER による仮想 Xbox 360 を用意しています。
- **既存のものを使い、誤魔化さない**: 純正ファームウェアの複製、認証の回避、機器識別子の偽装は行いません。外部コンポーネントはライセンスを確認し、[THIRD_PARTY_NOTICES.md](../../THIRD_PARTY_NOTICES.md) に記載します。
- **ローカルネットワークが基本**: インターネットへの直接のポート公開は対象外です。LAN 外からの利用は Tailscale 経由のインターネットモードで行います（[protocol/ARCHITECTURE.md](protocol/ARCHITECTURE.md) の「9. インターネットモード」を参照）。制御系は Tailscale に閉じ込め、映像・音声もまず Tailscale P2P で流します。

## 3. 全体像

```mermaid
flowchart LR
  subgraph PC[Windows PC]
    H[ホスト]
    V[仮想入力 VIIPER]
    G[ゲーム・デスクトップ]
    G --> H
    H --> V --> G
  end
  subgraph PF[Pocket Fit]
    C[クライアント]
    I[物理入力]
    T[タッチ]
    T --> C
    I --> C
  end
  H -->|映像・音声| C
  C -->|タッチ・入力・制御| H
  I -->|Bluetooth RFCOMM / HID| PC
```

| 経路 | 方向 | 内容 |
| --- | --- | --- |
| 映像・音声 | PC → Pocket Fit | TLS/TCP、または暗号化 UDP（FEC 付き）。2 回線にも対応 |
| 物理入力 | Pocket Fit → PC | Bluetooth（RFCOMM／HID）。USB-C 接続時と、Bluetooth 未接続時は配信経路に統合 |
| タッチ・文字入力 | Pocket Fit → PC | 配信経路 |
| 振動 | PC → Pocket Fit | Xbox 360 の振動を Android のバイブレーションへ返す |
| 制御・状態 | 双方向 | 接続管理、承認、設定、統計 |

## 4. 機能の方針

### 入力モード

- **ゲームパッド**: 標準の Bluetooth HID または RFCOMM、もしくは配信経路から送り、PC 側では VIIPER の仮想 Xbox 360 に変換します。
- **マウス**: 左スティックでカーソル、割当は変更可能です。START と SELECT の同時押しでゲームパッドと切り替わります。切り替えるときは、旧モードの押下状態をすべて解除します。
- **タッチ**: 配信画面のタップ・長押し・ドラッグ・2 本指スクロールを、映像表示領域から PC 画面の座標へ変換して送ります。黒帯、解像度変更、複数モニターを考慮します。
- **キーボード**: オンスクリーンキーボードと、マウスモードのキー割当を用意しています。

詳細な割当は [input/android の設計](input/android/DESIGN.md) を参照してください。

### 配信

- 映像は NVENC／AMF／Quick Sync／CPU のエンコーダーで AV1・HEVC・H.264 を送り、Android のハードウェアデコーダーで再生します。使えない組み合わせは自動でフォールバックします。
- バッファを溜めない方針です。欠落時は、フレームの破棄とキーフレーム要求で復帰します。
- 回線が混雑したときは、ビットレートを自動で下げます。さらに混雑が続くときは、適応ティアが FPS・解像度を一段ずつ下げ（1080p60 → 1080p40 → 1080p30 → 900p30 → 720p30 → 540p30 → 480p30）、回復したらゆっくり戻します。下げるのは速く、上げるのは遅くするのが原則です。
- 接続前に実際の配信経路を測る事前回線診断があり、適切な初期設定を出します。
- パケットロスには適応型 FEC と選択的再送で耐え、送信はパケットペーシングで均します。受信側は適応型ジッターバッファで到着のばらつきを吸収し、切断時は最大 5 回まで自動で再接続します。解像度が下がったときは、端末側の FSR 1 で表示解像度までアップスケールします。
- 既存のストリーミング実装（Sunshine／Moonlight など）は使わず、独自プロトコルです。

### 接続とセキュリティ

- 初回は、両端に表示される確認コードを照合し、Windows 側で端末を承認します。登録済みの端末は承認なしで再接続できます。
- 未認証の操作は拒否します。切断や入力が途絶えたときは、押下状態を解除します。
- Windows サービスモードで、UAC 画面やロック画面も配信・操作できます。ロック画面中は、登録済み端末だけを許可します。

## 5. 設計時に決めたこと

初期の設計で未確定だった事項と、現在の結論です。

| 論点 | 結論 |
| --- | --- |
| 配信基盤 | 既存実装を使わず、独自プロトコルで実装 |
| Bluetooth HID の複合（ゲームパッド＋マウス） | 5 ボタンマウスと 6KRO キーボードの複合 HID に対応。あわせて RFCOMM も用意 |
| XInput 専用ゲームへの対応 | VIIPER と `usbip-win2` による仮想 Xbox 360。ViGEmBus へのフォールバックもあり |
| ホットスポット | 専用実装は作らず、2 回線（UDP×2、FEC 分離）まで含めて同じ配信方式で扱う |
| USB | AOA は使わず、`adb reverse` による USB-C 配信（入力・振動も含む） |
| 振動フィードバック | 対応済み（既定オフ） |
| モニター選択 | 対応済み。Windows DisplayConfig 由来の実名・GPU・解像度一覧を Android へ共有し、ホーム画面から直接選択・配信中切替が可能 |
| 外出先からの PC 起動（WoL 中継、#48） | 対応済み。常時起動ホストへの認証済み Tailscale 経由依頼で LAN へマジックパケットを中継送信 |
| 仮想ディスプレイ（IDD、#49） | 見送り（署名・保守コスト大。ヘッドレス固定が必要ならダミープラグ、または任意導入の外部 IDD を既存モニター選択で利用） |
| NVENC／AMF SDK 全面直接制御移行（#50） | 見送り（NVIDIA 直結は既存の `PocketFitNvenc.exe` で直接制御済み、その他は FFmpeg に任せるハイブリッド構成を維持） |

## 6. 範囲外・制約

- インターネット越しの利用（ポート公開、リレーなど）。ただし Tailscale 経由のインターネットモードは実装済み（[protocol/ARCHITECTURE.md](protocol/ARCHITECTURE.md) の「9. インターネットモード」を参照）
- 純正機器の識別子の偽装、純正ソフトウェアの流用
- Pocket Fit のファームウェアや端末固有の機能に依存する動作は、端末ごとに確認が必要です（例: Bluetooth HID Device プロファイルの許可、`FEATURE_PartialFrame` の対応）。詳細は [video/android の設計](video/android/DESIGN.md) を参照してください。

## 7. 参考情報

- [Android BluetoothHidDevice](https://developer.android.com/reference/android/bluetooth/BluetoothHidDevice)
- [Android Open Accessory](https://source.android.com/docs/core/interaction/accessories/protocol)
- [Windows モバイルホットスポット](https://support.microsoft.com/en-us/windows/experience/connectivity-networking/use-your-windows-device-as-a-mobile-hotspot)
- [VIIPER](https://github.com/Alia5/VIIPER)、[usbip-win2](https://github.com/vadimgrn/usbip-win2)
