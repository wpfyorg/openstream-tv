# OpenStream TV — native Android app

This directory holds OpenStream TV's native Android application: a Kotlin / Jetpack Compose
(for TV) foundation imported from OwnTV and re-pointed at OpenStream TV's identity. It
replaces the earlier Java "bundled Rust server" companion app; the standalone server
distribution itself is unchanged and lives in the repository root (it is retired in PR 5).

## Status (PR 1)

The app builds, installs and launches as `org.wpfy.openstreamtv` with a real native UI and
working D-pad focus. It is a scaffold: **no TV provider can be configured yet**, so a fresh
install opens a truthful "No provider configured" screen instead of a fake sign-in or
playback. Provider adapters (JioTV, JioTV+, Fastway, Airtel Xstream, Tata Play, PlayboxTV,
VZY), the catalog/EPG connection and Media3 playback land in PRs 2–4 on top of the hooks
kept here.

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

Branding: the launcher label is OpenStream TV, but the launcher icon, banner and the
in-app OwnTV play-mark/wordmark artwork still come from upstream OwnTV (GPLv3). The OwnTV
name and mark are attributed to the OwnTV project (https://github.com/ahXN00/OwnTV), and
the wordmark art is credited upstream to its designer @m3th0d93 (OwnTV issue #227). These
assets are replaced as part of the OpenStream TV identity pass. The OpenStream TV name and
identity are this repository's own; no upstream trademark rights are claimed.

The imported foundation still compiles upstream's optional service integrations, even though
PR 1 reaches none of them: TMDB metadata, OpenSubtitles, and the Weblate translation
catalogue remain the work of those projects and are credited there. OpenStream TV claims no
ownership of them.

Licensing: the app layer is GPLv3, like upstream (`LICENSE` here is OwnTV's GPLv3 text,
unmodified). The rest of this repository keeps its own root license.

## Changes relative to upstream OwnTV

- `applicationId` is `org.wpfy.openstreamtv` so an install never touches another app or its
  data; the Kotlin/Gradle namespace stays `tv.own.owntv` so the imported sources and their
  resource references compile unchanged.
- Display identity is "OpenStream TV" (`ost_app_name` in the app's own
  `res/values/strings.xml`; the launcher label uses it in every locale).
- The upstream onboarding wizard (M3U/Xtream/Stalker source forms, the LAN/QR remote
  companion listener, remote backup import) is compiled but unreachable: every state that
  would open it now composes `features/setup/NoProviderScreen.kt`, the truthful PR 1
  no-provider state. With no profile creatable from the UI, the profile gate, the shell,
  its Add-a-source/backup/share/export entry points and the self-update dialog are all
  unreachable too. PR 2 replaces the gate with real OpenStream provider sign-in.
- `REQUEST_INSTALL_PACKAGES` (upstream's in-app self-update install permission) is removed
  from the manifest; the update code paths remain unreachable in the shell.
- Release-signing/edge-key lookups no longer read an upstream maintainer's private
  out-of-repo properties file; only environment variables and Gradle properties are used.
- CI (`.github/workflows/android-app.yml`) builds debug APKs and both flavors' debug unit
  tests with the pinned wrapper instead of packaging the Rust server, and asserts a
  launchable native APK under the new package id (package/label, both launcher categories,
  arm64-v8a + armeabi-v7a native engine, no bundled Rust executable).

## Building

```sh
cd android
./gradlew assembleDebug                            # both ABI flavors' debug APKs
./gradlew testStandardDebugUnitTest testX86_64DebugUnitTest   # JVM unit tests, both flavors
```

Toolchain is pinned by the import: Gradle 9.8.2 through the wrapper, a JDK 25 daemon via
`gradle/gradle-daemon-jvm.properties` (the wrapper provisions it), AGP 9.4.0 / Kotlin
2.4.20 per `gradle/libs.versions.toml`, and Android SDK platform `android-37.0`
(`compileSdk 37`). Provide an SDK via `local.properties` (`sdk.dir=…`) or `ANDROID_HOME`.
Build inputs also include `tools/i18n/` (the pre-build hardcoded-text gate; needs Python 3)
and `app/src/main/generated/baselineProfiles/` (the recorded startup journey).

Flavors: `standard` (arm64-v8a + armeabi-v7a — the 32-bit ARM STB build) and `x86_64`
(emulator). Debug APKs land in
`app/build/outputs/apk/<flavor>/debug/app-<flavor>-debug.apk`.
