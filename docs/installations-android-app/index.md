---
title: Android TV and phone app
description: Download the native OpenStream TV app for Android TV, Fire TV and phones, sign in to a provider, watch Live and Guide, and use Downloads and recordings.
category: Installation
keywords: [Android TV, Fire TV, Android, APK, Downloader, OwnTV, provider sign-in, live TV, recordings, downloads]
---

# 📺 Android TV and phone app

The Android app is a native Kotlin and Jetpack Compose player for Android TV, Fire TV, Google TV and phones. It signs in to a provider, shows Live and the programme guide, and plays channels inside the app. There is no local server and no external IPTV player to install. The app replaces the earlier bundled-server companion.

![OpenStream TV welcome screen on Android TV](../images/android-tv-welcome.png)

---

## ⬇️ Step 1: Download the app

Use the **standard ARM** build for an Android TV box, Fire TV stick, Google TV device or phone. It contains both `arm64-v8a` and `armeabi-v7a`, so it installs on 32-bit and 64-bit ARM hardware. Use the **x86_64** build only in an emulator.

The latest stable release is **v1.8.0**. Download it from the [releases page](https://github.com/wpfyorg/openstream-tv/releases/latest):

| Asset | Use |
| :--- | :--- |
| [`openstream-tv-native-android-1.8.0-standard-arm.apk`](https://github.com/wpfyorg/openstream-tv/releases/download/v1.8.0/openstream-tv-native-android-1.8.0-standard-arm.apk) | Any ARM TV, Fire TV or phone. This is the normal download. |
| [`openstream-tv-native-android-1.8.0-x86_64-x86_64.apk`](https://github.com/wpfyorg/openstream-tv/releases/download/v1.8.0/openstream-tv-native-android-1.8.0-x86_64-x86_64.apk) | x86_64 emulator only. |
| [`openstream-tv-native-android-latest-arm.apk`](https://github.com/wpfyorg/openstream-tv/releases/download/v1.8.0/openstream-tv-native-android-latest-arm.apk) | Version-less ARM alias. It is published only when a release includes the Android assets; the Downloader code points here. |

### Downloader code for Fire TV and Android TV

On a TV without a browser, install the [Downloader](https://www.aftvnews.com/downloader/) app and enter code **8890844**. You can also open <https://aftv.news/8890844> from another device to see where the code goes. It points at the latest release's version-less ARM APK. That alias is attached only when the release includes the Android assets; if the code has no file, download the v1.8.0 APK above.

After the APK downloads, Downloader opens Android's installer. Allow installs from Downloader when Android asks, then finish the install.

### Copy the APK with ADB or USB

If the device has developer options and ADB enabled:

```sh
adb install -r openstream-tv-native-android-1.8.0-standard-arm.apk
```

You can also copy the APK to a USB drive and open it with a file manager on the TV. Android may ask you to allow your file manager to install unknown apps the first time.

> [!IMPORTANT]
> The app is distributed outside the Play Store. The first native install must be sideloaded. Older `openstream-tv-android-app-*.apk` files and OpenWrt `.apk` packages are legacy assets and are not the TV app.

Minimum Android version is Android 8.0 (API 26). The package name is `org.wpfy.openstreamtv`.

---

## ⚙️ Step 2: Set up the app

Open **OpenStream TV** from the TV's app row. The first launch is a short wizard. Use the remote's D-pad to move, OK to select, and Back to return.

1. **Language.** Keep the system language or choose one of the 28 translations.
2. **Display.** Set UI zoom, font size and the launcher icon. The preview updates as you change each row.
3. **Before you start.** Confirm that provider availability and channel access depend on your own signed-in account.
4. **Profile.** Choose **New profile**, enter a name, optionally pick an avatar, kids mode or a PIN, then choose **Create profile**.
5. **Add a provider.** Choose **Providers**, **Add-ons**, or **Skip for now**. You can add either later from **Settings**.

![Display setup on Android TV](../images/android-tv-display.png)

![Choose a provider or add-ons during setup](../images/android-tv-add-source.png)

### Connect a provider

Open **Settings › Providers & guide › Providers**, or choose **Add source › Providers** from the playlist screen. Select a provider and choose **Sign in**.

![Provider list on Android TV](../images/android-tv-providers.png)

| Provider | Sign-in | Native playback |
| :--- | :--- | :--- |
| **JioTV** | Mobile number and OTP | Yes |
| **JioTV+** | Mobile number and OTP, plus the JioFiber/AirFiber connection when the number has more than one | Yes |
| **Fastway** | Username and password | Yes. The provider API uses plain HTTP for sign-in and re-authentication, so use a trusted network. |
| **VZY** | Guest access, no account | Yes |
| **iptv-org** | Guest access, no account | Yes |
| **Airtel Xstream** | Mobile number and OTP | Sign-in and catalogue only while native stream resolution is pending |
| **Tata Play** | Mobile number and OTP, then choose the LIT/DTH connection | Sign-in and catalogue only while native stream resolution is pending |
| **PlayBox TV** | Mobile number and OTP | Sign-in and catalogue only while native stream resolution is pending |

A signed-in provider becomes the active provider. With more than one provider signed in, open the provider pill in the header or **Settings › Providers & guide › Providers** and choose **Make active** to switch. Only one provider is active at a time, so Live, Guide and search follow it.

Provider sign-in supplies live channels and the programme guide. It does not import the provider's movie or series catalogue, and its `provider://` channels cannot be recorded. Movies, Series, recordings and downloads use an imported IPTV playlist instead.

Provider sign-in needs an internet connection. The app stores sessions on the device; they survive an in-place app update, but uninstalling the app or clearing its data removes them. To avoid another OTP when moving an existing JioTV or JioTV+ login, use [Move a provider login between installations](../account-provider-login-transfer/index.md) and **Settings › Providers & guide › Import/export provider logins**.

![Provider and guide settings on Android TV](../images/android-tv-provider-settings.png)

---

## ▶️ Step 3: Watch

The left rail opens the main screens:

| Screen | What it does |
| :--- | :--- |
| **Search** | Search the active source. |
| **Home** | Continue watching, guide highlights and recommendations from the active source. |
| **Live TV** | Channel list, preview, categories and favourites. Choose a channel to watch. |
| **TV Guide** | Programme grid with Now/Next, catch-up where the provider keeps it, reminders and recording. |
| **Sports** | The sports hub, when the build and provider expose it. |
| **Movies** | On-demand movie catalogue from an imported playlist that includes movies, with downloads. |
| **Series** | On-demand series catalogue from an imported playlist, with episode and season downloads. |
| **Downloads** | Recordings and downloaded Movies/Series from an imported playlist. |
| **More** | Settings, favourites, history and About. |

![Home on Android TV with no source selected](../images/android-tv-home.png)

Use these remote controls:

- D-pad moves focus; OK selects or plays.
- Back returns one screen; press Back from the top screen to leave the app.
- On a programme in the guide, open the programme menu to watch, set a reminder, record it once or record every showing. Recording is available for imported IPTV playlist channels, not provider sign-in channels.
- Long-press OK on a playlist channel in Live, or open its **Options** menu, to record now or schedule a recording. Provider channels do not offer these actions.
- On a phone, tap the same controls; long-press works where a menu is offered.

The **Provider** pill in the header changes the active source. **No source** means no provider or playlist is active yet.

### Link an existing playlist

If you already have an M3U playlist, open **Playlists › Add source › Add a playlist**. Enter its URL or choose an M3U file on the device. The app does not start a local server or expose a playlist URL to the network; the native player reads the source directly.

---

## ⏺️ Step 4: Downloads and recordings

The **Downloads** screen has three tabs: **Recordings**, **Movies** and **Series**. Recording and downloads use channels and on-demand entries from an imported IPTV playlist; provider sign-in channels are live-only and cannot be recorded.

![Downloads and Recordings on Android TV](../images/android-tv-downloads.png)

### Record playlist live TV

Recording is not offered for provider sign-in channels: their `provider://` stream is resolved only by the native player, and the recorder cannot open it. Import an IPTV playlist to record.

1. Open the **TV Guide** and choose a programme on a playlist channel, or open **Live** and open a playlist channel's **Options** menu.
2. Choose **Record** to start now, or **Schedule recording** to set a start and end time. From a programme you can also record every showing.
3. Open **Downloads › Recordings** to see the queue.

Recordings are grouped as **Now**, **Scheduled**, **Completed**, **Failed** and **Missed**. A completed recording plays in the app. A scheduled recording can be cancelled; a running one can be stopped; a failed or missed item can be retried where the playlist still offers it, or deleted. A finished recording whose file was moved outside the app shows that the file is missing and offers only **Delete**. Missed recordings carry the reason they did not happen.

### Download movies and series

1. Link an IPTV playlist that includes movies or series, then open **Movies** or **Series** and choose a title.
2. In the title's menu, choose **Download**, or **Download season** / **Download all episodes** for a series.
3. Open **Downloads** and use the **Movies** or **Series** tab to follow progress, play a finished download, or delete it.

The **Watching while downloading** row controls whether playback may start before a download finishes. **Download folder** shows where files are written. The default is the app's external files directory, for example `Android/data/org.wpfy.openstreamtv/files/OwnTV/TV` on a TV. Downloads and recordings are app files: removing the app or clearing its data deletes them, so keep anything you want to retain outside the app.

---

## 🧩 Add-ons and settings

### Stremio-compatible add-ons

Open **Settings › Content & metadata › Add-ons**, or choose **Add source › Add-ons** during setup. Add an HTTP(S) manifest URL from a Stremio-compatible add-on, then browse its catalogues. Direct HTTP(S) streams open in the app's own player. Torrents, YouTube links, external links and streams that require custom headers are listed but not played. Add-ons never receive your provider session or cookies.

### Settings

Open **More › Settings** to search all settings and pin the toggles you use most to **Quick**. The groups cover profiles, providers and guide data, appearance, layout, playback, recordings, storage and app updates.

![Settings on Android TV](../images/android-tv-settings.png)

---

## 🔄 Step 5: Update the app

Open **Settings › App › Check for updates**, or **Settings › About**. The app checks this repository's stable releases, downloads the exact APK for the device, verifies the package name, signing certificate and version, then hands it to Android's installer. Android shows the install confirmation; nothing installs silently.

The first update asks Android for permission to install from OpenStream TV: choose **Allow installs** and turn on **Install unknown apps** for the app. If the TV box has no system installer of its own, the app hands the verified APK to the installer that does exist on the device instead of waiting for one that never opens.

The first native build must be sideloaded. After that the app updates in place only when the new APK is signed with the same certificate. Debug builds can check for releases but cannot replace themselves with a signed release. The Downloader code points at the latest release's ARM alias; if that release does not include it, use the v1.8.0 APK above.

---

## 🎮 Remote and phone behaviour

- **Android TV and Fire TV:** D-pad navigation with a focus ring. OK opens a text field and the on-screen keyboard; Back closes the keyboard. The TV file browser is used where the system has no document picker.
- **Phone and tablet:** touch targets and the same screens in a compact layout. Text fields use the normal Android keyboard, and system document pickers handle provider-login transfer files.
- **Profiles:** each profile keeps its own favourites, history, Home rows and recordings. A kids profile has simplified browsing; a PIN can lock a profile.

---

## 🔧 Troubleshooting

| Symptom | Cause | Fix |
| :--- | :--- | :--- |
| Installer says "App not installed" | The APK does not match the device ABI or conflicts with an older build | Use the standard ARM APK on a TV or phone, or the x86_64 APK only in an x86_64 emulator. If an older native build must be removed, first copy any recordings or downloads you want to keep and export JioTV/JioTV+ logins from that build's **Import/export provider logins** where offered; other providers need a fresh sign-in. Then uninstall and install again. |
| Downloader cannot install the APK | Android has not allowed installs from Downloader | Open the prompt, allow **Install unknown apps** for Downloader, then run the APK again. |
| No channels appear | No provider is active, sign-in failed, or the provider returned no catalogue | Check the provider pill in the header, open **Settings › Providers & guide › Providers**, and confirm the provider shows as signed in. |
| A provider will not play | The provider is sign-in/catalogue only, or the account is not entitled to the channel | Airtel Xstream, Tata Play and PlayBox TV do not resolve native streams yet. For the others, check the subscription and try another channel. |
| Live stops when the app closes | Android stopped the app in the background | Open the app again. Recording and downloads continue only while Android keeps the app's work alive. |
| Recording is **Missed** | The channel was unavailable, the app was stopped, or the window had already passed | Open the recording to read the reason. Retry it if the programme is still available. |
| A completed recording says its file is missing | The file was moved or deleted outside the app | Delete the row. Keep recordings inside the app folder for in-app playback. |
| Update says it cannot install | The installed build is debug-signed or signed with a different key | Sideload the signed release once. After that, same-key updates install in place. |
| Update is stuck, or the install confirmation never appears | The TV box has no system installer for Android to open, or installs from OpenStream TV are not allowed yet | Choose **Allow installs** when the update asks. If it still does not open, use **Device installer** in the update dialog to hand the APK to another installer app on the device, or sideload the release from GitHub. |
| Playback is black or stalls | Provider stream or network problem | Try another channel, check the connection, and see [Fix video stuck on loading](../fix-video-stuck-loading/index.md). |

---

## 🛠️ Build from source

The app lives in `android/` and uses the Gradle wrapper pinned by the project. Install Android Studio or the Android SDK, then build a debug APK:

```sh
cd android
./gradlew assembleStandardDebug
```

The APK lands in `app/build/outputs/apk/standard/debug/`. Release builds require the project's signing key. See [android/README.md](https://github.com/wpfyorg/openstream-tv/blob/main/android/README.md) for the SDK version, flavors, the `versionCode` rule and the updater's signing requirements.

## Open source

The app layer is based on [OwnTV](https://github.com/ahXN00/OwnTV) under GPLv3. The build guide records the upstream revision and the source for packaged dependencies. OpenStream TV's own branding, provider adapters and updater are part of this repository.

---

For the Rust server and IPTV playlist instead, see [Install OpenStream TV](../installations/index.md). To run the server on an Android phone in a terminal, see [Install with Termux](../installations-termux/index.md).
