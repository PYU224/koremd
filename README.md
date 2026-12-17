# KoreMD / これＭＤ（マジ）？

<div align="center">

<img src="public/icon.png" width="360">

[![License: MIT](https://img.shields.io/badge/License-MIT-yellow.svg)](https://opensource.org/licenses/MIT)
[![Platform](https://img.shields.io/badge/platform-Android-green.svg)](https://www.android.com/)

**A Markdown Editor with Wi-Fi Direct Sharing for Android**

**Wi-Fi Direct機能を搭載したAndroid用Markdownエディタ**

<p>
<img src="fastlane/metadata/android/en-US/images/phoneScreenshots/1.png" width="200" alt="Preview">
<img src="fastlane/metadata/android/en-US/images/phoneScreenshots/2.png" width="200" alt="Editor">
<img src="fastlane/metadata/android/en-US/images/phoneScreenshots/5.png" width="200" alt="Wi-Fi Direct sharing">
</p>

[English](#english) | [日本語](#japanese)

</div>

---

## English

### Overview

KoreMD is a Markdown editor for Android that features Wi-Fi Direct file sharing capabilities. Edit Markdown files offline and share them directly with nearby devices without an internet connection.

### ✨ Features

#### ✍️ Markdown Editing
- Real-time preview
- Syntax highlighting
- Easy markup insertion with toolbar
- Auto-save functionality
- Keyword search

#### 📡 Wi-Fi Direct Sharing
- No internet connection required
- High-speed transfer to nearby Android devices
- 10-50x faster than Bluetooth
- Supports large Markdown files
- Autonomous Group Owner for reliable connections

#### 📁 File Management
- Manage multiple Markdown files
- Import/Export files
- File sharing functionality

#### 🌍 Multi-language Support
- Japanese
- English

### 🛠️ Tech Stack

- **Framework**: Vue 3 + Ionic Framework 8
- **Build Tool**: Vite
- **Mobile Framework**: Capacitor 8
- **Language**: TypeScript
- **State Management**: Pinia
- **Markdown Processing**: marked + highlight.js

### 📦 Installation

#### Prerequisites

- Node.js 18+ (Recommended 24.13.0+)
- npm 9+
- Android Studio (for Android development)

#### Setup

```bash
# Install Node
wget -q -O /tmp/nodejs.tar.xz https://nodejs.org/dist/v24.13.0/node-v24.13.0-linux-x64.tar.xz
sha256sum -c <<< 'e798599612f4bb71333a3397ab0d095fd62214e115aea45aa858a145fc72d67e  /tmp/nodejs.tar.xz'
tar xf /tmp/nodejs.tar.xz -C /opt
export PATH="${PATH}:/opt/node-v24.13.0-linux-x64/bin"

# Install dependencies
npm install

# Build Wi-Fi Direct plugin
cd wifi-direct-plugin
npm install
npm run build
cd ..

# Build web assets
npm run build

# Sync Capacitor
npx cap sync android
```

### 🚀 Development

#### Start Development Server

```bash
npm run dev
```

#### Build

```bash
# Web build
npm run build

# Sync for Android build
npx cap sync android

# Open in Android Studio
npx cap open android

# Without Android Studio
cd android
./gradlew assembleRelease
```

### 🚢 Releases

Pushing a tag such as `v1.1.13` runs `.github/workflows/release.yml`. It checks that the tag matches the version in `package.json`, `package-lock.json` and `android/app/build.gradle`, builds and signs the APK, creates a GitHub release with that version's notes from `CHANGELOG.md`, and publishes the release to [Zapstore](https://zapstore.dev) using `zapstore.yaml`.

Repository secrets:

| Secret | Value |
| --- | --- |
| `ANDROID_KEYSTORE_BASE64` | The release keystore, base64-encoded |
| `ANDROID_KEYSTORE_PASSWORD` | Keystore password |
| `ANDROID_KEY_ALIAS` | Key alias |
| `ANDROID_KEY_PASSWORD` | Key password (leave unset if it equals the keystore password) |
| `ZAPSTORE_SIGN_WITH` | The Nostr `nsec` (or bunker URL) that publishes to Zapstore. Without it, the Zapstore step is skipped |

Store screenshots and the feature graphic are in `fastlane/metadata/android/*/images/`.

### 📱 Using Wi-Fi Direct Sharing

#### Basic Flow

1. **Start sharing on both sender and receiver devices**
   - Tap the Wi-Fi icon at the bottom left of the editor
   - Tap "Start Sharing" in the modal

2. **Device Discovery**
   - Ensure both devices are nearby
   - Wait for devices to appear in the list

3. **Connection**
   - Sender: Tap to select the target device
   - Wait for connection to establish

4. **File Transfer**
   - Sender: Tap "Send Markdown"
   - Receiver: File is automatically received and saved

#### Important Notes

- **Android Only**: Wi-Fi Direct is only available on Android devices
- **Permissions Required** (dialog shown automatically on first use):
  - All versions: Location permission (`ACCESS_FINE_LOCATION`)
  - Android 13 and above: Nearby Wi-Fi devices permission (`NEARBY_WIFI_DEVICES`)
  - Both dialogs appear when you first tap "Start Sharing" 
- **Wi-Fi Enabled**: Wi-Fi must be turned on
- **Proximity**: Devices must be close to each other (typically within 10m)

### 🔧 Troubleshooting

#### Permission Dialog Does Not Appear

1. Go to Settings → Apps → KoreMD → Permissions
2. Enable **Location** → select "While using the app"
3. Enable **Nearby devices**
4. Restart the sharing feature

#### Devices Not Detected

1. Check if Wi-Fi is enabled on both devices
2. Check if location services are enabled
3. Verify app permissions are granted (see above)
4. Try "Stop Sharing" and start again

#### Connection Fails

1. Restart devices
2. Turn Wi-Fi off and on again
3. Restart the app

### 📄 License

MIT License

### 👤 Author

PYU

### 🙏 Acknowledgments

- [Ionic Framework](https://ionicframework.com/)
- [Vue.js](https://vuejs.org/)
- [Capacitor](https://capacitorjs.com/)
- [marked](https://marked.js.org/)
- [highlight.js](https://highlightjs.org/)

---

## Japanese

### 概要

KoreMDは、Wi-Fi Direct機能を搭載したAndroid用のMarkdownエディタです。オフラインでMarkdownファイルを編集し、インターネット接続なしで近くのデバイスと直接共有できます。

### ✨ 主な機能

#### ✍️ Markdown編集
- リアルタイムプレビュー
- シンタックスハイライト
- ツールバーによる簡単な記法挿入
- 自動保存機能
- キーワード検索機能

#### 📡 Wi-Fi Direct共有
- インターネット接続不要
- 近くのAndroidデバイスへ高速転送
- Bluetoothの10〜50倍の転送速度
- 大きなMarkdownファイルも転送可能
- Autonomous Group Owner機能による確実な接続

#### 📁 ファイル管理
- 複数のMarkdownファイルを管理
- ファイルのインポート/エクスポート
- ファイル共有機能

#### 🌍 多言語対応
- 日本語
- 英語

### 🛠️ 技術スタック

- **フレームワーク**: Vue 3 + Ionic Framework 8
- **ビルドツール**: Vite
- **モバイルフレームワーク**: Capacitor 8
- **言語**: TypeScript
- **状態管理**: Pinia
- **Markdown処理**: marked + highlight.js

### 📦 インストール

#### 前提条件

- Node.js 18以上 （24.13.0以上推奨）
- npm 9以上
- Android Studio（Android開発用）

#### セットアップ

```bash
# Install Node
wget -q -O /tmp/nodejs.tar.xz https://nodejs.org/dist/v24.13.0/node-v24.13.0-linux-x64.tar.xz
sha256sum -c <<< 'e798599612f4bb71333a3397ab0d095fd62214e115aea45aa858a145fc72d67e  /tmp/nodejs.tar.xz'
tar xf /tmp/nodejs.tar.xz -C /opt
export PATH="${PATH}:/opt/node-v24.13.0-linux-x64/bin"

# Install dependencies
npm install

# Build Wi-Fi Direct plugin
cd wifi-direct-plugin
npm install
npm run build
cd ..

# Build web assets
npm run build

# Sync Capacitor
npx cap sync android
```

### 🚀 開発

#### 開発サーバーの起動

```bash
npm run dev
```

#### ビルド

```bash
# Webビルド
npm run build

# Androidビルド用に同期
npx cap sync android

# Android Studioを開く
npx cap open android

# Android Studio無しの場合
cd android
./gradlew assembleRelease
```

### 🚢 リリース

`v1.1.13` のようなタグを push すると `.github/workflows/release.yml` が動きます。タグと `package.json`・`package-lock.json`・`android/app/build.gradle` のバージョンが一致するか確認し、APKをビルド・署名して、`CHANGELOG.md` のそのバージョンの内容でGitHubリリースを作成し、`zapstore.yaml` を使って [Zapstore](https://zapstore.dev) に公開します。

リポジトリのSecrets：

| Secret | 内容 |
| --- | --- |
| `ANDROID_KEYSTORE_BASE64` | リリース用キーストアをbase64にしたもの |
| `ANDROID_KEYSTORE_PASSWORD` | キーストアのパスワード |
| `ANDROID_KEY_ALIAS` | 鍵のエイリアス |
| `ANDROID_KEY_PASSWORD` | 鍵のパスワード（キーストアと同じなら未設定で可） |
| `ZAPSTORE_SIGN_WITH` | Zapstoreに公開するNostrの `nsec`（またはbunker URL）。未設定ならZapstoreへの公開は行いません |

ストア用のスクリーンショットとフィーチャーグラフィックは `fastlane/metadata/android/*/images/` にあります。

### 📱 Wi-Fi Direct機能の使い方

#### 基本的な流れ

1. **送信側と受信側の両方で「共有を開始」をタップ**
   - エディタ画面左下のWi-Fiアイコンをタップ
   - モーダルで「共有を開始」をタップ

2. **デバイスの検出**
   - 両方のデバイスが近くにあることを確認
   - デバイスリストに相手のデバイスが表示されるまで待機

3. **接続**
   - 送信側でデバイスを選択してタップ
   - 接続が確立されるまで待機

4. **ファイル転送**
   - 送信側: 「Markdownを送信」をタップ
   - 受信側: 自動的にファイルを受信・保存

#### 注意事項

- **Android専用機能**: Wi-Fi DirectはAndroidデバイスのみで利用可能
- **権限が必要**（初回使用時に自動でダイアログが表示されます）:
  - 全バージョン: 位置情報権限（`ACCESS_FINE_LOCATION`）
  - Android 13以上: 付近のデバイス権限（`NEARBY_WIFI_DEVICES`）
  - 「共有を開始」を最初にタップしたときに両方のダイアログが表示されます
- **Wi-Fi接続**: Wi-FiがONになっている必要があります
- **近距離**: デバイス同士が近くにある必要があります（一般的に10m以内）

### 🔧 トラブルシューティング

#### 権限ダイアログが表示されない

1. 設定 → アプリ → これMD(マジ)? → 権限 を開く
2. **位置情報** → 「アプリの使用中のみ許可」を選択
3. **付近のデバイス** → 許可
4. 共有機能を再起動

#### デバイスが検出されない

1. 両方のデバイスでWi-FiがONになっているか確認
2. 位置情報サービスがONになっているか確認
3. アプリに必要な権限が付与されているか確認（上記参照）
4. 「共有を停止」してから再度「共有を開始」を試す

#### 接続に失敗する

1. デバイスを再起動
2. Wi-Fiを一度OFFにしてから再度ONにする
3. アプリを再起動

### 📄 ライセンス

MIT License

### 👤 作者

PYU

### 🙏 謝辞

- [Ionic Framework](https://ionicframework.com/)
- [Vue.js](https://vuejs.org/)
- [Capacitor](https://capacitorjs.com/)
- [marked](https://marked.js.org/)
- [highlight.js](https://highlightjs.org/)

---

<div align="center">

**Made with ❤️ by PYU**

Supporting Moldova 🇲🇩 | モルドバを支援 🇲🇩

Links<br>
https://linksta.cc/@pyu224

</div>