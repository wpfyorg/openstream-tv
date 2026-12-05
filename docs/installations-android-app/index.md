---
title: Install the Android TV and phone app
description: Install OpenStream TV, sign in to a provider and watch directly in the Android app.
category: Installation
keywords: [Android TV, Android, APK, IPTV, provider sign-in, live TV]
---

# Android TV and phone app

OpenStream TV uses the OwnTV interface and plays channels directly on Android TV and phones.

## Build and install

Choose the **standard** APK for ARM Android TVs and phones or the **x86_64** APK for a compatible emulator. The [Android app workflow](https://github.com/wpfyorg/openstream-tv/actions/workflows/android-app.yml) builds debug APKs for testing. Alternatively, build locally with Gradle.

```sh
cd android
./gradlew assembleDebug
```

See the [Android build guide](https://github.com/wpfyorg/openstream-tv/blob/main/android/README.md) for the SDK requirements and APK paths. Install the APK on a device that permits sideloading.

Published, signed builds use the names `openstream-tv-native-android-<version>-standard-arm.apk` and `openstream-tv-native-android-<version>-x86_64-x86_64.apk`. The earlier bundled-server Android APK and OpenWrt packages are legacy assets.

## Sign in and watch

1. Open **More › Settings › Providers & guide › Providers**, or open **Providers** during setup.
2. Select a provider. Enter the account details and any one-time code in the app, or enable guest access where offered.
3. Choose **Make active** from a signed-in provider's actions. With multiple providers signed in, the provider selector also switches between them.
4. Open **Live** or **Guide** and select a channel. Use the TV remote D-pad and OK on TV or tap the channel on a phone.

Native live playback supports JioTV, JioTV+, Fastway, VZY and IPTV-org. VZY and IPTV-org offer guest access. Airtel Xstream, Tata Play and PlayboxTV have sign-in and catalogue support while native playback for them is pending. Programme data varies by provider.

## Check for updates

Open **Settings › App › Check for updates** or **More › About**. The updater checks the project's GitHub releases for a newer compatible APK. Before installation it validates the package name, signing certificate and version. Android shows an installation confirmation.

A release must have the same signing certificate as the installed app to update it in place. Debug builds can check for releases, but a release signed with a different certificate cannot replace them in place.

## Open source

The Android app uses [OwnTV](https://github.com/ahXN00/OwnTV) under GPLv3. The [build guide](https://github.com/wpfyorg/openstream-tv/blob/main/android/README.md#provenance) records the upstream revision and source for its packaged dependencies.
