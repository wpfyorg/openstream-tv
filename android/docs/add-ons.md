# Stremio-compatible add-ons (native Android)

OpenStream TV can browse Stremio-compatible HTTP add-ons that the viewer adds themselves. The
feature is native Android only; it does not use the Rust/server distribution, a playlist, a local
server, an external player or any provider session.

## Where it lives

- **Playlists › Add a source › Add-ons**, or **Settings › Content & metadata › Add-ons** (also in Settings search).
- The same route manages the library, catalogs, item metadata and stream choices on TV and phone.
- In a non-kids profile, manage and browse installed TV add-ons in **Settings › Content & metadata › Add-ons**.
  **Movies › Add-ons** and **Series › Add-ons** both open **Add-on entertainment**, with `movie`, `series`, and mixed
  `other` catalogues. Mixed items keep their original IDs and use an episode picker when the
  add-on supplies episodes. A channel inside a TV catalogue may use an `other` stream route;
  the app keeps that route without putting the channel in the Entertainment source list. Choosing
  a channel opens a supported `Auto` choice if present, otherwise the first supported direct
  stream. Back returns to the choices so another stream can be selected manually. Neither view
  changes the active provider, playlists, or guide.
- Direct HTTP(S) choices open in the app's own full-screen Media3 player window.

### Use add-ons as your only Live TV source

1. Choose **Add-ons** during adult profile setup or open it from Settings. Install a compatible
   TV add-on and select **Process channels**. A provider account and M3U playlist are not needed.
   Before merging duplicates, processing drops a source route if the add-on does not declare a
   stream resource for that item's type and ID. Other eligible routes for the same channel remain.
   Processing does not open streams: a listed channel can still be offline when you tune it.
2. Choose **Add-on channels** from the header's **Sources** picker, or choose **Make active** for
   the add-on row in **Settings → Playlists**. Wait for the active confirmation, then choose
   **Open Live TV** to browse the selected source without starting a tune. It can be your only
   source. The same selection applies to the header, Playlists and the TV Guide. The Guide shows
   the cached channels on its normal timeline. Browsing does not start playback; choosing a
   channel resolves its live stream at tune time.
3. In Live TV, the horizontal strip over the list and preview offers topic, country and language
   choices. Topics use exact public feed editions or recognized catalogue categories, not add-on
   or provider names.
   **Browse options → Add-ons** opens Settings, where **Channel filters** keeps the detailed
   multi-select for catalogue groups, countries or languages. Language facets are ISO 639-3 codes
   from the matched public feed; nothing is inferred from a title, script or country.
   Choices within a field are alternatives; choices across fields must all match. **Unclassified**
   finds rows without that metadata; **All Categories** is the reset. A device region, when
   present, is a suggestion only and is not applied automatically.
4. Optionally select **Add EPG → TV guide presets**, review the filled-in XMLTV address, and explicitly
   select **Add & sync**. An add-on row shows programmes only when an opted-in preset has an exact
   binding and cached data for that channel. The add-on Guide shows channels with listings first;
   unmapped rows stay visible and searchable without a schedule. The
   Guide never borrows provider or playlist schedules, matches by name, or offers catch-up,
   recording, reminders, favourites or manual EPG tools for add-on rows. Standalone XMLTV guides
   can still be added through the normal EPG form for other supported sources.

The live list and side pane show reviewed public logos where available, or eligible artwork already
advertised in the catalogue. Reviewed public references are available after a cold start even when
advertised artwork has not been refreshed. OpenStream neither requests per-channel details for
artwork nor persists private catalogue addresses. The guide can still work without a logo.

See [maintaining the channel data](addon-channel-data.md) for provenance, preset coverage and the
review/update workflow.

### Cloudstream through CNCVerse Bridge

Install your own CNCVerse Bridge manifest here to browse its enabled Cloudstream extensions and
play compatible direct streams inside OpenStream TV. Stremio itself is not needed. The Bridge
still resolves streams; OpenStream TV does not install or execute Cloudstream `.cs3` packages.
A Bridge entry can contain both a direct stream and a project-support website link. Only the
media choice is playable.

## Protocol surface

The implementation follows the published
[Stremio add-on protocol](https://github.com/Stremio/stremio-addon-sdk/blob/master/docs/protocol.md):

- `manifest.json` resolves the add-on's name, resources, catalogs and advertised extras.
- `catalog/{type}/{id}.json` and `catalog/{type}/{id}/{extra}.json` list items. Search, skip,
  and genre are sent only for a catalogue that advertises them. The genre picker uses those
  advertised choices. Large responses admitted by the HTTP and item limits are displayed in
  local windows rather than rendering every row at once.
- `meta/{type}/{id}.json` supplies item details and videos.
- `stream/{type}/{id}.json` supplies stream choices. For `tv`, streams always use the channel id
  even when metadata lists programmes.
- The manifest URL's parent path is the transport base, including any opaque path segments and
  empty segments. Query strings and credentials on the manifest URL are not copied to resource
  requests. The canonical URL itself must also fit the URL ceiling, so a value that only grows
  after percent-encoding is rejected before it is stored.
- Both common manifest shapes are accepted: `tv` catalogs/resources and the classic
  `movie`/`series` ("other") shape, including short string resources and typed resource objects.
  A typed resource that omits `idPrefixes` matches every id; only a short string resource inherits
  the manifest's `types` and `idPrefixes`, as the protocol specifies.
- An unknown required `extra`, or a required genre with no advertised choices, marks the catalogue
  unsupported. A catalogue that requires a search or genre waits for that input.
- Direct HTTP(S) streams whose URL has no file extension are probed with one bounded, credential-free
  read; an HLS or DASH playlist is then opened with the matching Media3 source instead of failing as
  progressive media.

## Safety and limits

- Manifest URLs and the normalised manifest snapshots live in an app-private, AES-GCM-encrypted
  file under `noBackupFilesDir`, keyed by a dedicated AndroidKeyStore alias. A manifest URL can
  carry a private configuration token, so it is never stored in plain text.
- API reads use the existing bounded, no-redirect catalogue reader: a 20-second whole-read
  deadline, cancellation propagation, per-response byte ceilings (256 KiB manifest, 2 MiB
  catalog/meta/stream), and fixed error messages that never echo a URL, body or header. JSON is
  rejected above a nesting depth before the recursive parser runs.
- At most two add-on reads run at once. Parsed arrays and strings are capped (add-ons 20,
  catalogue responses 5,000 entries, streams 100, videos 300, skip 100,000). Manifest URLs are length-checked in
  both raw and canonical form.
- Artwork uses a separate credential-free client with a 30-second whole-call deadline; the
  long-lived media client's stall-only policy is kept for playback. The extensionless-stream probe
  is limited to 4 KiB and five seconds.
- The API client and the media client have no cookie jar and strip `Authorization`, `Cookie` and
  `Proxy-Authorization` from every request. No provider session, account token or provider header
  is ever attached to an add-on request.
- A stream may declare a bounded `User-Agent` or an origin-only HTTPS `Referer` through
  `behaviorHints.proxyHeaders.request`. These hints are applied only to the stream's original HTTPS
  origin (scheme, host, and port), not to a new origin after a redirect, catalogue requests,
  artwork, or DRM license requests. Header values are not stored with the add-on.
- Media redirects are followed only between HTTP(S) destinations without user info; HTTPS is never
  downgraded to HTTP. Every redirect hop passes the same check.
- Torrents, YouTube ids, external links, Usenet/archives, non-HTTP(S) URLs, and streams that
  require credential headers, other custom request headers, or response-header rewrites are
  **represented as unsupported choices** and are never played.

## Tests

`app/src/test/java/tv/own/owntv/features/addons/` covers manifest/catalog/meta/stream parsing,
URL construction with opaque path segments and search/skip, unsupported choices, encrypted storage
and tamper/bound handling, the library install/update/remove/cap rules, and the HTTP request shape
and credential guard. Fixtures under `app/src/test/resources/addons/` are synthetic; no private
endpoint is used by tests or logs.
