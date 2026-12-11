# OpenStream TV — native Android app

OpenStream TV is a standalone Kotlin and Jetpack Compose app for Android TV and phones.
Sign in, select an active provider, browse Live and Guide, and watch inside the app.
The earlier bundled-server Android companion is retired.

## Architecture

We port provider auth, session refresh, catalogue and stream resolution to Kotlin. OwnTV's
Compose screens and Android lifecycle use those adapters directly, keeping session storage,
channel selection and playback in the same process. This also lets the Android build share
one Media3 playback path without distributing a Rust executable or adding a JNI API.

Provider sessions are stored on-device. The selected provider drives the channels and guide
shown by OwnTV. Media3 handles HLS, DASH and supported Widevine or ClearKey streams, with
provider headers scoped to their intended network requests. JioTV, JioTV+, Fastway, VZY and
IPTV-org have native live playback adapters. Airtel Xstream, Tata Play and PlayboxTV currently
have sign-in and catalogue support; their native stream resolution is pending.

**Fastway transport:** Fastway's provider API uses plain HTTP. Initial sign-in and automatic
playback re-authentication send the Fastway password without TLS on that connection. Use it only
on a network you trust. The Android license request to PallyCon uses HTTPS.

## Provenance

The app layer is imported from OwnTV, a GPLv3 Android TV IPTV client, at commit
`6c2b5ce88c1fc588aa9b7227028e4c4cd146fdf5` (the "Pin core 1.0.72" merge, 2026-11-22) of
https://github.com/ahXN00/OwnTV. Upstream file headers, comments, `.gitattributes` and
`.gitignore` are preserved verbatim. That is the newest app tree that builds against the core
version pinned below; upstream commits after it depend on unreleased core APIs. Imported:
`app/`, `baselineprofile/` (the test-only baseline-profile recorder), the Gradle wrapper and
version catalog (`gradle/`, `gradlew`, `gradle.properties`, `settings.gradle.kts`),
`tools/i18n/` (the locale catalogue and the hardcoded-text gate the app build runs), the
repository hygiene files, and the font license notices (`extras/font-licenses/`). Not
imported: upstream repository workflows and release tooling, developer docs, screenshots and
marketing `extras/`.

OwnTV's engine arrives as two pinned library artifacts, resolved from OwnTV's public
Maven repository (`https://ahxn00.github.io/OwnTV_Core/maven`):

| Artifact | Version | Source |
| --- | --- | --- |
| `tv.own.owntv:core` | 1.0.72 | https://github.com/ahXN00/OwnTV_Core/tree/core-1.0.72 |
| `tv.own.owntv:player-core` | 1.0.72 | https://github.com/ahXN00/OwnTV_Core/tree/core-1.0.72 |

Packaged native code and its source:

- `tv.own.owntv:libmpv` `2026.11.0` (transitive via `player-core`) — the prebuilt
  mpv/FFmpeg engine, built from https://github.com/ahXN00/OwnTV_libmpv/tree/v2026.11.0
  (tag `v2026.11.0`, commit `5c09e5910bc9844a0727d46fca070756f02aa14a`). Its `.so` files are
  packaged per-ABI (see "Flavors" below); ffmpeg and mpv are LGPL/GPL components whose
  sources are available at that repository and tag.
- Bundled fonts (JetBrains Mono, Lora, Playfair Display, Plus Jakarta Sans, Poppins,
  Dancing Script) carry their SIL OFL 1.1 notices in `extras/font-licenses/`.

Branding: the launcher label, icon, TV banner, cold-start splash and in-app logo are OpenStream
TV's own artwork, taken from `design/logo/` in this repository. The app carries its own copies of
those assets, which override the same-named `owntv_*` resources in `tv.own.owntv:core` (see the
mapping in `design/logo/README.md`); only the core colour-variant launcher grounds
(`owntv_icon_bg_*`) and the OwnTV UI code they sit behind are reused unchanged. The OwnTV name
and its upstream code stay attributed to the OwnTV project
(https://github.com/ahXN00/OwnTV), and the earlier OwnTV wordmark art is credited upstream to its
designer @m3th0d93 (OwnTV issue #227); the core-derived GPLv3 app layer and its credits are
unchanged. The OpenStream TV name and identity are this repository's own; no upstream trademark
rights are claimed.

The imported foundation also includes upstream's optional TMDB metadata and OpenSubtitles
integrations and its Weblate translation catalogue. Those projects are credited upstream.

Licensing: the app layer is GPLv3, like upstream (`LICENSE` here is OwnTV's GPLv3 text,
unmodified). The rest of this repository keeps its own root license.

## Changes relative to upstream OwnTV

- `applicationId` is `org.wpfy.openstreamtv` so an install never touches another app or its
  data; the Kotlin/Gradle namespace stays `tv.own.owntv` so the imported sources and their
  resource references compile unchanged.
- Display identity is "OpenStream TV" (`ost_app_name` in the app's own
  `res/values/strings.xml`; the launcher label uses it in every locale).
- The upstream onboarding wizard (M3U/Xtream/Stalker source forms, the LAN/QR remote
  companion listener, remote backup import) is compiled but not offered by the native
  add-source paths: provider sign-in and linking an existing playlist are the supported
  routes. The self-update dialog is reachable again and now uses the app-owned signed updater
  described below.
- `REQUEST_INSTALL_PACKAGES` is declared for the app-owned signed updater. It downloads only this
  repository's native release APK, verifies the package, signer and versionCode, and hands it to
  Android's PackageInstaller, which still shows the system install confirmation. There is no quiet
  install and no install of the retired bundled-server companion or an OpenWrt package.
- Release-signing/edge-key lookups no longer read an upstream maintainer's private
  out-of-repo properties file; only environment variables and Gradle properties are used.
- CI (`.github/workflows/android-app.yml`) builds debug APKs and both flavors' debug unit
  tests with the pinned wrapper instead of packaging the Rust server, and asserts a
  launchable native APK under the new package id (package/label, both launcher categories,
  arm64-v8a + armeabi-v7a native engine, no bundled Rust executable).

## JioTV channel availability

The account-plan evidence reader and its current scope are documented in
[docs/jiotv-channel-availability.md](docs/jiotv-channel-availability.md).

## Stremio-compatible add-ons

**Settings › Content & metadata › Add-ons** installs user-supplied Stremio-compatible HTTP add-ons
and browses their catalogs, metadata and direct HTTP(S) stream choices in the native Media3 player.
The library is encrypted in app-private storage; API and media requests carry no provider session,
cookies or authorization headers. See [docs/add-ons.md](docs/add-ons.md) for the supported protocol
shape, limits and the choices that are shown but not played (torrents, YouTube, external links,
Usenet and header-gated streams).

## Low-end TV performance

For a reproducible UI frame-timing check on a 2 GiB set-top box, see
[Measuring D-pad responsiveness on a low-end TV](docs/low-end-tv-performance.md).

## Building

```sh
cd android
./gradlew assembleDebug                            # every ABI flavor's debug APK
./gradlew testStandardDebugUnitTest testX86_64DebugUnitTest   # JVM unit tests, both flavors
```

Toolchain is pinned by the import: Gradle 9.8.2 through the wrapper, a JDK 25 daemon via
`gradle/gradle-daemon-jvm.properties` (the wrapper provisions it), AGP 9.4.0 / Kotlin
2.4.20 per `gradle/libs.versions.toml`, and Android SDK platform `android-37.0`
(`compileSdk 37`). Provide an SDK via `local.properties` (`sdk.dir=…`) or `ANDROID_HOME`.
Build inputs also include `tools/i18n/` (the pre-build hardcoded-text gate; needs Python 3)
and `app/src/main/generated/baselineProfiles/` (the recorded startup journey).

Flavors: `standard` (arm64-v8a + armeabi-v7a — one APK that installs on every ARM TV device),
`arm64` (arm64-v8a only), `armv7` (armeabi-v7a only — 32-bit STBs) and `x86_64` (emulator).
Debug APKs land in `app/build/outputs/apk/<flavor>/debug/app-<flavor>-debug.apk`.

## Signed in-app updates

The app checks `wpfyorg/openstream-tv` releases from **Settings › App › Check for updates** and
from **More › About**, and the existing startup check still runs once per launch when
**Check on startup** is enabled. The update dialog, status card, labels and changelog view are the
imported OwnTV ones; there is no separate updater screen.

The checker is app-owned (`features/update/AppUpdateManager.kt`) rather than core's generic
`UpdateManager`, which would accept any `.apk` asset in the latest release. Core's updater stays
disabled (`CoreBuildInfo.releaseRepo = ""`). A release is offered only when all of these hold:

- it is a published, stable `vX.Y.Z` release with no leading-zero components (drafts and
  prereleases are ignored);
- it contains the exact APK asset for this device:
  `openstream-tv-native-android-<version>-standard-arm.apk` for arm64-v8a/armeabi-v7a, or
  `openstream-tv-native-android-<version>-x86_64-x86_64.apk` for x86_64 emulators. The
  `arm64-v8a` and `armeabi-v7a` split assets and the version-less Downloader alias are ignored
  here, so a device that sideloaded a split still updates with the universal ARM APK;
- the asset version matches the release tag, has a positive size, and its URL is HTTPS on
  `github.com/wpfyorg/openstream-tv/releases/download/...`; and
- the tag's release versionCode is higher than the installed app's versionCode.

The download client follows redirects by hand and rejects any hop that is not HTTPS, has a port or
user info, or is not one of GitHub's allowlisted download origins before the next request. The
downloaded APK is then checked for package name, exact signer-set equality, versionName and
versionCode, a non-debuggable build, and a minSdk the device satisfies. This app does not ship
signing-key rotation; Android still performs its own signature/lineage validation during install.

The checker reports "up to date" only when a published native APK exists and is not newer than
the installed app; until the first native asset is published it says that no signed native release
exists yet instead of claiming the legacy asset is current.

The tag versionCode is `major*10000 + minor*100 + patch`, so `v1.8.0` is `10800`. Minor and patch
are at most two digits and none may use a leading zero. The release workflow injects the same value
as `VERSION_CODE` and checks the APK's canonical package/version/label plus its arm or x86_64
native-code entries.

**First signed release.** In-app updates cannot begin with a debug-signed or differently signed
install. The first native APK published under the names above must be signed with the release key,
and the installed app must have been signed with that same certificate, or Android refuses the
replacement before it starts. The existing `v1.7.0` assets are the retired
`openstream-tv-android-app-*.apk` companion and OpenWrt `.apk` packages; they are deliberately
ignored. A user moving from that build (or from the debug/test STB build, whose `versionCode` is
`99999`) must sideload the first signed native APK once. Debug builds may still read release
metadata, but the manager refuses to install over a debug build or a different signer.

Downloads are bounded (4 MiB release JSON, 150 MiB APK), go only through this app's own clean
HTTP client, and never read provider sessions, OTPs or ADB state. The user must press **Update
now** and then confirm Android's installer prompt (the first time, Android may also ask to allow
installs from OpenStream TV); nothing installs in the background. The PackageInstaller callback is
an explicit, non-exported app receiver created with a mutable PendingIntent (required at targetSdk
35+), and it is accepted only for the exact session this process committed. Uncommitted sessions are
abandoned and the staged APK is deleted on every path.

The release workflow's `android-native` job in `.github/workflows/release.yml` is opt-in: set the
repository variable `OPENSTREAM_ANDROID_RELEASES_ENABLED` to `true` to build and attach the signed
APKs on stable `v*` tags. When the variable is unset or `false`, the job is skipped and the normal
Rust/server release still publishes. When it is enabled, missing signing secrets or a native
build/sign failure on a stable tag fails the release rather than publishing an incomplete native
update. It uses the existing signing contract (`KEYSTORE_FILE`, `KEYSTORE_PASSWORD`, `KEY_ALIAS`,
`KEY_PASSWORD`) and the repository secrets `ANDROID_KEYSTORE_BASE64`,
`ANDROID_KEYSTORE_PASSWORD`, `ANDROID_KEY_ALIAS` and `ANDROID_KEY_PASSWORD`; no secret is stored in
the repository. The decoded keystore is removed in an `always()` step.

Each stable release then attaches four versioned APKs plus one version-less alias:

| Asset | Device |
| --- | --- |
| `openstream-tv-native-android-<version>-standard-arm.apk` | any ARM TV device (arm64-v8a + armeabi-v7a) |
| `openstream-tv-native-android-<version>-arm64-v8a.apk` | 64-bit ARM sticks and boxes |
| `openstream-tv-native-android-<version>-armeabi-v7a.apk` | 32-bit ARM STBs |
| `openstream-tv-native-android-<version>-x86_64-x86_64.apk` | x86_64 emulator only |
| `openstream-tv-native-android-latest-arm.apk` | alias of `standard-arm`, stable name for the Downloader code |

## Downloader short code

The AFTVnews Downloader app accepts a numeric code from the [AFTVnews URL
shortener](https://go.aftvnews.com/) in place of a URL. Point the code at

```
https://github.com/wpfyorg/openstream-tv/releases/latest/download/openstream-tv-native-android-latest-arm.apk
```

which resolves through GitHub's `latest` release to the version-less alias above. Because the alias
name never changes, one submitted code keeps serving the newest stable ARM APK; no new code is
needed per release. The alias is the universal ARM build, so it installs on 32-bit and 64-bit TV
hardware alike. Emulator users with x86_64 builds should keep using the versioned asset directly.
