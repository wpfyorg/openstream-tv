---
title: Install OpenStream TV
description: Choose an installation method for Linux, macOS, Windows, OpenWrt, Termux, Docker or a source build.
category: Installation
keywords: [install, Linux, macOS, Windows, OpenWrt, Raspberry Pi, SBC, Termux, Docker]
---

# 📦 Install OpenStream TV

OpenStream TV runs as a server on a computer, a router or a container. Pick the guide for the machine that will host it.

| Platform | Guide | Notes |
| :--- | :--- | :--- |
| **Linux** | [Install on Linux](../installations-linux/index.md) | x86_64, 64-bit ARM, ARMv7, 32-bit x86 |
| **Raspberry Pi and SBCs** | [Install on an SBC](../installations-sbc/index.md) | aarch64, armv7l; no ARMv6 |
| **macOS** | [Install on macOS](../installations-macos/index.md) | Apple silicon and Intel |
| **Windows** | [Install on Windows](../installations-windows/index.md) | x64, x86, ARM64 |
| **OpenWrt** | [Install on OpenWrt](../installations-openwrt/index.md) | apk/opkg package with a procd service |
| **Android TV / Fire TV / phone** | [Android app](../installations-android-app/index.md) | native player; no server or external IPTV app |
| **Android with Termux** | [Install with Termux](../installations-termux/index.md) | terminal install on the phone |
| **Docker** | [Install with Docker](../installations-docker/index.md) | published GHCR image |
| **Docker Compose** | [Compose setup](../installations-docker-compose/index.md) | reusable compose.yaml |
| **Manual binary** | [Manual release binary](../installations-manual-binary/index.md) | verify and install by hand |
| **Beta prerelease** | [Install a beta build](../installations-beta/index.md) | adds the beta providers; no Docker image |
| **Source** | [Build from source](../installations-build-from-source/index.md) | Cargo build, optional OpenWrt packages |

---

## 🧩 Full or Slim

| Variant | Contains | Use it when |
| :--- | :--- | :--- |
| **`full`** | The server, the Svelte web interface and the IPTV files | You want the browser UI. This is the default. |
| **`slim`** | The server and IPTV files, no browser UI | The host has no browser, or you only need M3U and EPG. |

> [!NOTE]
> Every supplied installer verifies the download against the release's `SHA-256` manifest before installing.

Stable releases contain **JioTV, JioTV+ and Fastway**. **Airtel Xstream, PlayboxTV, Tata Play and VZY** exist only in the hyphenated prereleases such as `v1.6.0-beta.2`, which `latest` never selects. [Install a beta build](../installations-beta/index.md) explains how to pin one.

---

## ▶️ After Installing

**Full build, with the web interface:**

1. Complete [first launch](../getting-started-first-launch/index.md) to set the admin password.
2. Sign in to a provider in [Accounts](../account/index.md).

**Slim build, headless:**

1. Sign in from a terminal with the login command for your provider — `ost login otp` for JioTV, or the matching `ost tv+ login` or `ost fastway login`; see [CLI commands](../configuration-cli/index.md).
2. Point your IPTV client at the playlist URL the server prints at startup, which carries its `/k/<key>/` access segment.

The slim build has no browser interface, so nothing on this page needs a browser.

**Both builds:** keep the server on a trusted network, or follow [network access and HTTPS](../configuration-network-security/index.md) before exposing it.

[Back to the help centre](../help-centre/index.md).
