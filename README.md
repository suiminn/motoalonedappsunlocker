# Moto Cloned Apps Unlocker

Motorola 端末の設定にある「Cloned apps（アプリのクローン）」で、対応アプリ以外もクローンできるようにする Xposed モジュールです。
クローンしたアプリは、再起動後も Moto のランチャーに表示されます。

## 動作確認済み

- motorola edge 70 max（Android 17 / A171WWH.15-43）

## 使い方

1. [Releases](https://github.com/suiminn/motoclonedappsunlocker/releases) から `ClonedAppsUnlocker.apk` を入れる
2. LSPosed でモジュールを有効にし、スコープに「設定」と Moto のランチャー（`com.motorola.launcher3`）を選ぶ（既定で選ばれます）
3. 端末を再起動する（または設定とランチャーを強制停止する）
4. 設定の「Cloned apps」を開き、クローンしたいアプリをオンにする

## 注意

- クローンの候補に出るのは、自分で入れたアプリ（ランチャーに表示されるもの）だけです。
  Play ストアなどプリインストールのシステムアプリは、更新済みのものも含めて出ません。
- アプリを入れたり消したりすると、一覧は自動で更新されます。

## 仕組み

クローンできるアプリの一覧は framework-res の `array/cloneable_apps` にあり、
設定アプリ（クローン画面）と Moto のランチャー（クローン側のアプリをどれだけ表示するか）がこれを読んでいます。

- `Resources.getStringArray` をフックし、このリソースが読まれたときだけ、元の一覧にインストール済みのアプリを足して返す
- アプリ内部のクラスには触れず、リソース名で判定するので、設定やランチャーが更新されても壊れにくい
- 足すアプリの一覧はキャッシュし、アプリの追加・削除・変更があったときだけ作り直す

## ビルド

Gradle は使わず、Android SDK の build-tools だけでビルドします（platform は android-33 以上が必要）。

```bash
./build.sh
```

`ClonedAppsUnlocker.apk` ができます。SDK の場所、署名鍵、バージョンなどは環境変数で変えられます（`build.sh` の先頭を参照）。
