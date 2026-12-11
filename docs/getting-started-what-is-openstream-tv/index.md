---
title: What Is OpenStream TV?
description: Understand live channels, programme guide, IPTV playlists, JioTV+ and on-demand video.
category: Getting Started
keywords: [about OpenStream TV, features, JioTV, JioTV+, TV+, live, IPTV]
---

# What Is OpenStream TV?

OpenStream TV is a small server that runs on a device you control. You open its web interface to browse live channels, select a programme, and watch where your account and device are supported. Its main screen has **Channels**, **On demand**, and **Settings**.

It can provide:

- A channel list with search, category and language filters, HD and availability indicators.
- An in-browser live player with quality controls, programme details, and a programme guide.
- Movies and series in **On demand**, subject to JioTV+ connectivity, catalogues and provider rights.
- An **M3U playlist** (a list of channel stream links) and an **XMLTV/EPG guide** (a TV schedule file) for compatible IPTV applications.
- Admin access, connection status, and account setup in **Settings**.
- A slim server build with IPTV features and no Svelte web interface.

## JioTV account and JioTV+

A **JioTV account** provides the normal JioTV channel source. **JioTV+** is the optional second account and source; the older name **Extras** still appears in some places. JioTV+ is disabled by default, and availability depends on how the server was configured. A JioTV+ subscription or provider entitlement may be needed for some titles and channels. A channel shown on screen is not a promise that your account can play it.

You also create a separate **admin password** to protect the OpenStream TV web interface. This password is not your JioTV mobile-number login.

## Native Android app

The **Android TV, Fire TV and phone app** is a separate native player. It does not run this server: it signs in to a provider on the device, shows Live and the programme guide, and plays channels in the app. It also records live TV and downloads movies and series. See [Android TV and phone app](../installations-android-app/index.md).

## What OpenStream TV does not guarantee

Not every channel is playable on every browser. Protected streams may require a working DRM/Widevine environment and a secure HTTPS browser origin. OpenStream TV cannot grant subscriptions or bypass regional, account, provider or licensing restrictions.

Continue with [system requirements](../getting-started-requirements/index.md) or [Getting Started in 5 Minutes](../getting-started-in-5-minutes/index.md).
