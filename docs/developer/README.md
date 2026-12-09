# 開発者向けドキュメント

機能は **映像・音声部（video）** と **操作部（input）** に分かれ、それぞれ **Windows 側** と **Android 側** があります。各ディレクトリに、構成と責務をまとめた `ARCHITECTURE.md` と、設計判断と過去の不具合をまとめた `DESIGN.md` を置いています。

| | Windows ホスト | Android クライアント |
| --- | --- | --- |
| **映像・音声**（Windows が送信、Android が受信） | [video/windows](video/windows/ARCHITECTURE.md) / [設計](video/windows/DESIGN.md) | [video/android](video/android/ARCHITECTURE.md) / [設計](video/android/DESIGN.md) |
| **操作**（Android が送信、Windows が受信） | [input/windows](input/windows/ARCHITECTURE.md) / [設計](input/windows/DESIGN.md) | [input/android](input/android/ARCHITECTURE.md) / [設計](input/android/DESIGN.md) |

- [OVERVIEW.md](OVERVIEW.md): 目的と設計原則。最初に読むもの
- [protocol/ARCHITECTURE.md](protocol/ARCHITECTURE.md): 両側にまたがる通信プロトコル、ポート、認証、ネットワーク境界

## ファイルの使い分け

- **`ARCHITECTURE.md`**: 現在の構成、責務、データの流れ、仕様。コードを読む前の地図です。
- **`DESIGN.md`**: なぜそうしたか、過去の不具合の原因と対策、端末や回線の制約。

性能の実測値、検証の手順、残タスクは、このリポジトリには含めていません。
