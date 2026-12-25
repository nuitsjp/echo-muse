# echo-muse

[Echo Muse](https://echo-muse.dev/) · [はじめ方](https://echo-muse.dev/notes/getting-started) · [開発ノート・AI 用プロンプト](https://echo-muse.dev/notes) · [RSS](https://echo-muse.dev/rss.xml) · [更新情報（JSON・プロンプトなし）](https://echo-muse.dev/updates.json)

Amazon Echo Show 5（第2世代 / `C76N8S` / コードネーム `cronos`、LineageOS 18.1）上で Meta の [muse-gadget-sdk](https://github.com/meta/muse-gadget-sdk) プロトコルおよび「Hey Muse」ウェイクワードエンジンをネイティブ動作させ、Alexa のようにハンズフリー音声対話とリアルタイム字幕・公式アバター表示を行う Android スマートディスプレイ実装です。

このプロジェクトは「自分で作って育てる喜び」を楽しむためのものであり、ビルド済み APK の配布は行っていません。手元のパソコンでソースコードからビルドしてインストールしておくことで、以降は[開発ノート](https://echo-muse.dev/notes)のプロンプトや自由なカスタマイズを使い、同じ署名鍵のままペアリング情報を消さずに機能を上書き追加できます。

## 構成

このリポジトリーでは Android アプリを開発します。サイト（echo-muse.dev）と開発ノートの記事は別のリポジトリーで管理しています。

Muse Gadget プロトコル（BLE Community Pairing v5、`Noise_XX_25519_AESGCM_SHA256` 多重化トランスポート、Device API、リアルタイム音声／動画通話、公式アバター同期、`sound.play` MP3 再生、MediaCodec H.264 デコーダー）および「Hey Muse」ウェイクワードエンジン（`libmuse_opus.so` / `libmuse_wakeword.so`、`arm64-v8a`・`armeabi-v7a` 両 ABI 同梱）は、JitPack 経由で [`muse-gadget-android`](https://github.com/nuitsjp/muse-gadget-android) の `media-rtc` / `wakeword` モジュールを利用します。

| パス | 役割 |
| --- | --- |
| `app/src/main/java/jp/nuits/echomuse/audio/` | Echo Muse 固有の 24kHz モノラル `AudioRecord` マイク入力（`AndroidMic24kCapture`）、24kHz PCM 合成チャイム（`EarconPlayer`：検知・接続完了・終了） |
| `app/src/main/java/jp/nuits/echomuse/service/` | 常駐 ForegroundService（`EchoMuseService`）、音量・明るさ・メディア再生・表示カード・端末状態（`echomuse.health`）・会話先（`chat.*`）・`sound.play` のコマンド連携、`CommandPermissions`、`MediaControls`、ADB 制御用 `AdminCommandReceiver`（`android.permission.DUMP` 保護） |
| `app/src/main/java/jp/nuits/echomuse/ui/` | Echo Show 5 の 960×480 横長タッチ画面向け UI（四辺外周シグナルフレーム＋左右2カラム構成、焼き付き防止モーション、夜間減光モード） |
| `scripts/set-sdk-token.ps1` | PC から ADB 経由で SDK トークン（`mgst_...`）の登録と BLE ペアリング受付開始を行う補助スクリプト |
| `scripts/gpio-privacy-button.kl` | 本体上部マイクミュートボタン（`gpio-privacy-button` / `key 116`）が `Generic.kl` で `POWER`（画面消灯・ロック）に割り当てられるのを防ぎ、`WAKEUP` に分離するためのキーレイアウト定義（`/system/usr/keylayout/gpio-privacy-button.kl`） |

## 初めて導入する

### 0. Echo Show 5 本体の準備とパソコン側の前提環境

必要な機材と導入全体の流れは「[Echo Muse のはじめ方](https://echo-muse.dev/notes/getting-started)」にまとめています。Echo Show 5（第2世代 / 型番 `C76N8S`）を購入時の状態から準備する場合は、順に次の記事を参照してください。

1. [Echo Show 5 第二世代のアンロック方法](https://echo-muse.dev/notes/echo-show-startup)（ブートローダーのアンロック・TWRP 導入・初期バックアップ）
2. [Echo Show 5 第二世代への LineageOS 18.1 導入方法](https://echo-muse.dev/notes/echo-show-lineageos)（LineageOS 18.1 書き込み・Wi-Fi 国コード `JP` とミュートボタン設定・USB デバッグ有効化）
3. [Echo Show 5 第二世代への Echo Muse 導入方法](https://echo-muse.dev/notes/echo-muse-install)（Windows パソコンでのビルド環境準備からインストール・ペアリングまでの詳細手順と AI 読取用 Markdown 版）

パソコン側には以下のツールを用意します（`app/build.gradle.kts` で JitPack 上のビルド済みネイティブライブラリ付き SDK を参照しているため、Android NDK や Python は不要です）。

- **Git** および **JDK 17 以上**（例：Eclipse Temurin 17）
- **Android SDK**（`platforms;android-35` および `build-tools;35.0.0`。Android Studio 同梱の SDK、または Command Line Tools で導入し、環境変数 `ANDROID_HOME` かリポジトリー直下の `local.properties` の `sdk.dir` でパスを指定します）
- **Android SDK Platform-Tools（`adb`）**（上の手順で `C:\echo-unlock\platform-tools\adb.exe` に展開済みのものをそのまま利用できます）

### 1. ソースコードの取得（Fork 推奨・アカウントなしでも開始可能）

- **GitHub アカウントをお持ちの方（推奨）**：このリポジトリーを **Fork** してからご自身の URL を `git clone` すると、育てたカスタマイズ履歴をご自身の GitHub に保管できます。
- **GitHub アカウントをお持ちでない方**：アカウント作成なしで、公式リポジトリーをそのまま `git clone` して始められます（後からアカウントを作成し、非公開リポジトリーや Fork を作って `git remote set-url origin <自分のURL>` → `git push -u origin main` で履歴ごと移行することも可能です）。

```powershell
git clone https://github.com/nuitsjp/echo-muse.git C:\echo-muse
cd C:\echo-muse
```

環境変数 `ANDROID_HOME` を設定していない場合は、Android SDK の場所を `local.properties` に記載します（例：`C:\android-sdk` に配置した場合）。

```powershell
Set-Content -LiteralPath C:\echo-muse\local.properties -Value 'sdk.dir=C:\\android-sdk' -Encoding ascii
```

### 2. テスト・ビルドと実機へのインストール

単体テスト・Lint・APK ビルドを実行します。

```powershell
cd C:\echo-muse
.\gradlew.bat :app:testDebugUnitTest :app:lintDebug :app:assembleDebug
```

USB デバッグで接続した Echo Show 5 へ、マイク・位置情報の権限付与付き（`-g`）で Debug APK をインストールし、再起動時や呼びかけ時の自動前面表示に必要な `SYSTEM_ALERT_WINDOW` を許可してアプリを起動します（以下は `C:\echo-unlock\platform-tools\adb.exe` を使う例です）。

```powershell
C:\echo-unlock\platform-tools\adb.exe install -r -g C:\echo-muse\app\build\outputs\apk\debug\app-debug.apk
C:\echo-unlock\platform-tools\adb.exe shell appops set jp.nuits.echomuse SYSTEM_ALERT_WINDOW allow
C:\echo-unlock\platform-tools\adb.exe shell am start -n jp.nuits.echomuse/.ui.MainActivity
```

配布版の実機利用には、手元のパソコンのデバッグ署名鍵（`%USERPROFILE%\.android\debug.keystore`）で署名された Debug APK を使います。別のパソコンでビルドした APK など署名が違うものは上書きできず、アンインストールするとペアリング情報も消えるため、上書き更新を続ける場合はこの署名鍵も保管してください。

### 3. 初回セットアップ（Muse アプリとのペアリング）

1. [gadgets.muse.ai/settings/sdk-tokens](https://gadgets.muse.ai/settings/sdk-tokens) で SDK トークン（`mgst_...`、48文字）を発行します。
2. Echo Show 5 を USB（または同一 LAN のワイヤレス ADB）で接続し、以下を実行してトークン登録と BLE ペアリング受付（10分間）を開始します（本体画面から直接入力することも可能です。`adb.exe` は `PATH`、`C:\echo-unlock\platform-tools`、Android SDK の順で自動検出します）。

```powershell
cd C:\echo-muse
powershell.exe -ExecutionPolicy Bypass -File .\scripts\set-sdk-token.ps1 mgst_xxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxx -OpenPairing
```

3. スマートフォンの **Muse** アプリを開き、**Settings > Devices > Developer mode** で **Allow community devices** を有効にします。
4. **Settings > Devices > ＋ (Add Device)** から、Echo Show 5 の画面に表示されている **`MuseGadgetXXXXXX`** を選択し、案内される現在の Wi-Fi 接続を選んで完了します。

ペアリング完了後は待機時計画面に移行し、**「Hey Muse」** と話しかけるか画面の **「タップして話す」** を押すだけでリアルタイム音声対話が始まります。あわせて、重要な通信更新の通知を Muse から受け取れるよう、下の **STEP 3（更新通知の登録）** を一度実行しておくことをおすすめします。

## すでに導入済みの方の更新（通信部品 SDK の導入・更新）

プロトコル実装やネイティブライブラリ（`libmuse_wakeword.so` / `libmuse_opus.so`）の更新・相互運用テストは [`nuitsjp/muse-gadget-android`](https://github.com/nuitsjp/muse-gadget-android) リポジトリー側で行い、開発者が Echo Show 5 の実機で動作を確認してから正式に公開します。

通信部品（Muse Gadget SDK、以後SDK）導入前の古い構成から移行する場合や、重要な更新通知を登録する場合は次の手順を使います。今のプロジェクトをバックアップし、別フォルダーでビルドした公式の最新版を Echo Show に上書きインストールします。**カスタマイズは自動では引き継がれません。** 独自機能は、公式版の動作を確認してから STEP 2 でバックアップから戻します。

| 手順 | 対象 | 内容 | 依頼先 |
| --- | --- | --- | --- |
| [STEP 1](https://echo-muse.dev/notes/muse-gadget-android#step-1) | 通信部品を初めて使う方 | バックアップして公式版に入れ替える | コーディング AI |
| [STEP 2](https://echo-muse.dev/notes/muse-gadget-android#step-2) | カスタマイズがある方 | 独自機能を戻す | STEP 1 と同じコーディング AI |
| [STEP 3](https://echo-muse.dev/notes/muse-gadget-android#step-3) | 通知を希望する方 | 更新通知を登録する | [Muse](https://muse.ai/) |

各ステップのリンク先で依頼文をコピーできます。通信部品を導入済みで、通知だけ登録したい方は STEP 3 へ進んでください。

**STEP 1 で署名が異なる場合はアンインストールせず、以前と同じ署名でビルドしてください。** アンインストールするとペアリング情報が消え、コードのバックアップからは復元できません。

公式版で接続・通話・「Hey Muse」・効果音を確認したら、カスタマイズがある方は STEP 2 に進みます。戻した機能を実機で確認するまで、バックアップを保管してください。カスタマイズがない方は STEP 1 で導入完了です。

導入済みの SDK を新しい版へ更新するときは、[SDK のリリース一覧](https://github.com/nuitsjp/muse-gadget-android/releases)で現在の版より新しい各版の「更新手順」を古い順に確認し、`app/build.gradle.kts` の `museGadgetSdkVersion` を対象のタグ（最新正式版は [`releases/latest`](https://github.com/nuitsjp/muse-gadget-android/releases/latest)）に更新して再ビルドします。

更新後に「保存した登録情報を読み込めません」と表示された場合は、画面の「再ペアリングを開始」を押し、上のペアリング手順4で登録し直してください。新しい登録が完了するまで以前の登録情報は残ります。Wi-Fi 候補が出ないときは、Echo Show の接続と画面のエラーを確認し、少し待ってから現在の接続を再検索してください。

## サイドチャットを指定して通話する

初めはメインチャットで話せます。話題を分けたくなったら、通話中に「リビングというサイドチャットを作って、次からそこで話したい」と頼みます。ID の取得や入力は不要です。

1. Muse に呼び名と切り替えの希望を伝えます。初回の送信を許可すると、新しいチャットに「このチャットを Echo Muse での会話に使います。」と送ります。作成を確認できなかった場合は選択を変えず、自動で再送もしません。
2. 今の通話はそのまま続きます。一度通話を終え、「Hey Muse」か画面のタップで次の通話を始めると、選んだ会話先につながります。音声・映像で共通です。それまでの会話はコピーされません。
3. 「今と次の会話先を教えて」「会話先を一覧にして」「次からメインに戻して」と頼めます。設定の **会話先** からも切り替えられます。画面で作るときは **＋ 新規作成** → 呼び名を入力 → **作成して切り替え** を選びます。

呼び名はこの端末で使う名前です。Muse 上のタイトルとは別に、1〜32文字で重複しない名前を付けてください。一覧にはメインと、この端末で現在のペアリング中に作った会話先が並びます。アプリを再起動しても選択は残ります。別のペアリングには引き継ぎません。

### 音声で会話先を変更できないとき

「Hey Muse」と画面のタップは同じ無音タイマーを使います。起動語で呼び出したときも小さな声を拾えるように、SDK の独立した5秒の誤起動判定は使いません。発話や応答がない場合は接続後約7秒で終了します。

USB 接続した PC から直近48件の診断記録を確認できます。記録はアプリのメモリ内にあり、プロセスが終了すると消えます。時刻は UTC です。

```powershell
adb shell dumpsys activity service jp.nuits.echomuse/.service.EchoMuseService
```

操作中に見る場合は `adb logcat -T 1 -s EchoMuseChat:I` を実行し、Ctrl+C で停止します。

- `call wake` は起動語、`call manual` はタップや管理用の発信です。`call idle_timeout` は無音タイマー、`call remote_stop` は Muse 側の停止指示を表します。
- `control registered` は制御接続の登録完了です。会話先と音量操作では `received` が要求の受信、`started` が引数検査後の実行開始、`ok` が端末側の処理成功です。`started` の前に `invalid_params` が出た場合は SDK が引数を拒否しています。`chat.create confirmation_required` は初回送信への承諾が指定されていないため、作成を見送ったことを示します。
- この診断には会話内容、呼び名、ID、認証情報、操作の引数を記録しません。設定画面からの会話先変更は音声操作の記録に含めません。

### 管理用に1回だけ指定する

既存のチャットの ID を直接指定して発信するには、下の `SIDE_CHAT_ID` を置き換えてください。音声と映像の切り替えはアプリの設定に従います。

```powershell
adb shell am broadcast -n jp.nuits.echomuse/.service.AdminCommandReceiver -a jp.nuits.echomuse.ACTION_START_CALL --es thread_id SIDE_CHAT_ID
```

- 指定は1回限りです。次の通話に引き継ぎません。空文字を指定した場合は発信しません。管理操作には既存の `android.permission.DUMP` が必要です。
- 開始要求を送った後は準備応答がなくても発信をやり直しません。終了を確認できない場合は起動語の待機を一時停止し、同じペアリングと VM で終了通知だけを再送します。終了を確認できず待機が戻らない場合は、通話が終わったことを確認して起動語を再度有効にしてください。
- 動作確認では、対象チャットで質問してから発信し、通話後に同じチャットで追質問します。メインや別のチャットへ内容が混入していないことも確認してください。発信操作の成功は開始の受付を表します。接続と会話先の確認は実機で行います。

## 音量・明るさ・音楽アプリの操作

Echo Muse を画面に表示した状態で依頼します。最初の利用時に Android の設定が開いたら、必要な権限を確認して Echo Muse への許可を選び、「戻る」で **2分以内** にアプリへ戻ってください。保留した操作を一度だけ実行し、結果を画面に表示します。許可せずに戻ると操作は取り消されます。

| 依頼の例 | 必要な設定 |
| --- | --- |
| 「音量を30%にして」 | 追加の許可は不要です。 |
| 「画面の明るさを40%にして」 | 「システム設定の変更」を許可します。端末全体の明るさが手動設定になります。 |
| 「音楽を止めて」「次の曲にして」「今の曲は何？」 | 「通知へのアクセス」を許可します。再生セッションのある音楽アプリが必要です。Echo Muse は通知本文を読み取ったり送信したりしません。 |

設定から戻った後の結果は端末に表示されます。詳しくは [権限の確認と Gadget SDK の調査結果](docs/muse-protocol-scope.md#操作に必要な権限と-muse-への応答) を参照してください。

## Muse が休止したとき

「Muse は休止中です」と表示されたら、スマートフォンか PC で [muse.ai](https://muse.ai/) を開き、ペアリングに使ったアカウントでログインしてください。VM が復帰すると Echo Muse が自動で再接続します。

再接続すると案内が消え、そのまま待受画面に戻ります。ガジェット単独で復帰できない現象は [Muse Gadget SDK の Issue #701](https://github.com/meta/muse-gadget-sdk/issues/701) でも報告されています。

## 電波法・運用上の注意

- LineageOS 導入時に `/system/vendor/build.prop` へ `ro.boot.wificountrycode=JP` を設定し、`Wifi Country Code = JP` で動作させています。
- 5GHz 帯の屋外・親機制限を避けるため、端末の Wi-Fi テザリング（SoftAP）機能は使用しないでください。

## ライセンス

本リポジトリーのコードは [MIT License](LICENSE) の下で公開されています。[`muse-gadget-android`](https://github.com/nuitsjp/muse-gadget-android) 経由で組み込まれるネイティブライブラリおよび依存ライブラリの著作権表示・ライセンス条件については [THIRD_PARTY_NOTICES.md](THIRD_PARTY_NOTICES.md) を参照してください。
