# きらファン オフライン APK

きららファンタジア 3.7.0 の元 APK から、オフライン起動用の APK（パッケージ名 `com.sparkle.kirarafantasia.offline`）をビルドします。

## 構成

```
.env                              ダウンロード元の設定（秘密情報・git 対象外）
.env.example                      .env のひな形
app/src/.../SetupActivity.java   初回起動時のセットアップ画面（Java）
scripts/build.py                  APK のビルドスクリプト
scripts/fetch_asset_manifest.py   S3 アセット一覧の取得スクリプト
assets/offline_assets.tsv         アセット一覧（自動生成・git 対象外）
local/                            ローカル専用の入力（git 対象外）
  original.apk                      元の 3.7.0 APK
  key.d / o.d                       アプリに埋め込むファイル
  keystore/offline.p12              署名鍵（更新用に必ず保持）
dist/                             ビルド結果（git 対象外）
build/                            ビルド作業用（git 対象外）
tools/apktool.jar                  自動ダウンロード（git 対象外）
```

## 動き

1. 初回起動時はセットアップ画面（`SetupLauncher`）が開きます。
2. `key.d` と `o.d` を所定の場所へコピーします。
3. S3 のアセットをそのまま（加工せず）端末へダウンロードします。
   - `Android/...` → `Android/data/<pkg>/files/a.b2/...`
   - `CRI/...` → `Android/data/<pkg>/files/c.r/...`
4. 全ファイルがそろうと、ランチャーを `GameLauncher`（Unity）に切り替えて起動します。次回以降はアイコンから直接ゲームが開きます。
5. 再セットアップしたい場合は、アプリをアンインストールしてから入れ直します。

## ビルド

必要なもの: JDK（java / javac / keytool）、Android SDK（build-tools、platform）、Python 3。

先に `.env.example` をコピーして `.env` を作り、値を入れてください。

```
SITE_URL=https://.../
MIRROR_HOST=...
MIRROR_PREFIX=.../
```

```sh
python scripts/build.py
```

ダウンロード元の値は `.env` から読み込み、ビルド時に `OfflineConfig.java` を生成して APK に埋め込みます。

出力: `dist/kirafan-offline-3.7.0.apk`

初回ビルド時に足りないファイルは自動で用意されます。

- `assets/offline_assets.tsv`: S3 から取得
- `tools/apktool.jar`: GitHub から取得
- `local/keystore/offline.p12`: 新しく生成（ただし別の鍵になるため、既存インストールへの更新には使えません）

## 注意

- `local/keystore/offline.p12` は更新に必要です。別の PC へ移すときも一緒に持って行ってください。パスワードは `scripts/build.py` の `KS_PASS` にあります。
- `local/` 配下（元 APK、`key.d`、`o.d`、署名鍵）と `.env` は公開しないでください。
