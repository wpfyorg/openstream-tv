---
title: Use IPTV Playlists and XMLTV Guide
description: Copy the private M3U playlist and optional XMLTV guide URL into a compatible IPTV player.
category: Using OpenStream TV
keywords: [IPTV, M3U, XMLTV, EPG, playlist, external player]
---

# Use IPTV Playlists and XMLTV Guide

OpenStream TV provides an **M3U playlist** for channel streams and an **XMLTV/EPG** URL for programme schedules. The URLs are available in **Settings → IPTV playlist**.

For IPTV devices on your LAN, start the server with `ost serve --host 0.0.0.0`. After it starts, it prints a LAN playlist URL for each detected private IPv4 address. Choose the address reachable by your player. The default localhost bind only accepts connections from the server itself.

1. Open the OpenStream TV web interface and select **Settings**.
2. Copy the **Playlist** URL and add it as a network playlist in your IPTV app.
3. If the server has EPG enabled, copy the **EPG** URL and add it as the app's XMLTV/guide source.
4. Refresh the playlist and guide in the IPTV app.

**Expected result:** the app imports the channels from the playlist and, when enabled and available, matches schedule data from the XMLTV guide. Provider availability and IPTV app support affect playback and programme matching.

## Choose the ordinary JioTV account view

In **Channels**, select **Available to watch** or **All channels**. The browser remembers the view; Settings copies playlist and guide links for that choice. For an existing IPTV subscription, append `?availability=all` (or `&availability=all` after another parameter) to request the complete catalogue. The playlist includes a matching guide link. Without this parameter, both use Available to watch.

Available combines IDs in the signed-in account's current packages with channels recently issued a live playback URL. A channel-specific playback API refusal is temporarily hidden. If there is no positive evidence, unknown channels stay visible. An empty base-package list, a premium label or a missing schedule does not establish a denial. To try an unconfirmed channel, select All. No automatic channel probes are made; JioTV still decides each playback request.

## Filter by channel language

Append `?l=Hindi,Tamil` to the copied **EPG** URL to include only Hindi and Tamil channels and their schedules. Add `Unspecified` to include channels whose provider supplies no language. Language names are case-insensitive. Omit `l` for the full guide.

The same parameter on the **Playlist** URL filters its channels and sets its embedded XMLTV URL to the same languages. The server filters the cached guide by channel language. This filter works with the language reported for the channel even when individual programmes use other languages.

Treat the playlist URL as a password: its `/k/…` access key grants access to the playlist. Keep it private. If it is exposed, use **Make a new key** in Settings, then replace the playlist URL in every IPTV app. Existing playlist URLs stop working after rotation.

The guide file is off unless server configuration enables EPG. See [server configuration](../configuration-reference/index.md) for the `epg` option and [Network access and HTTPS](../configuration-network-security/index.md) before making the server reachable from other devices.
