# Add-on channel data and TV guide presets

The public publication is [addon-channel-data.json](../app/src/main/assets/openstream/addon-channel-data.json).
It is both the offline APK seed and, once published on the canonical repository's main branch, the URL
the app can refresh. The publication holds **facts and crosswalks**, not a playlist or schedules.

## What is in the seed

- Release 3 publishes **1,769 public feed editions** (1,755 generated India editions plus the 14
  previously reviewed entries), each with exact aliases, origin country and ISO 639-3 audio
  languages. It is generated only from two pinned [iptv-org/database](https://github.com/iptv-org/database)
  files at revision `1834875e6a94259909e902d8167a670797b13352`: `channels.csv`
  (`687b6c0d…d5b89`) and `feeds.csv` (`fdd2d6fc…26434`). Its
  [LICENSE](https://github.com/iptv-org/database/blob/1834875e6a94259909e902d8167a670797b13352/LICENSE)
  is the Unlicense. The generator, tests and provenance manifest live in
  [`android/tools/channel-data`](../tools/channel-data/README.md). The app does not copy schedules
  or site logo imagery from the database.
- An entry is one **feed edition**, not a brand. A channel with several public feeds only publishes
  qualified aliases such as `Aaj Tak HD`, `Aaj Tak SD` or `Aaj Tak +1`; a bare `Aaj Tak` is not
  guessed into one of them. Claims are collected over the whole pinned registry, not only India:
  an alias claimed by two feed editions is dropped for both, including time-shift, HD/SD, regional,
  language or foreign editions. There is no display-priority winner; the only override is an alias
  explicitly present in the separate reviewed base. A bare title that is the name or alternate title
  of more than one public channel is never attached to another channel.
- Matching is exact after NFC normalization, whitespace collapse and case conversion — the normalizer
  the Android parser and the local projection share. There is no fuzzy matching, token dropping or
  inference from a title. Rows without a public edition match stay visible as Unclassified.
- Languages come from the public feed only. ISO 639-2/B codes are converted to ISO 639-3, `und` is
  dropped, and nothing is inferred from script, country or title. Unmatched rows keep the existing
  unknown-language facet.
- Categories use one canonical vocabulary: Entertainment, News, Infotainment, Music, Devotional,
  Educational, Lifestyle, Movies, Sports, Business, Kids and Shopping. Unknown public genres and
  channels with no public category stay Unclassified. The reset is **All Categories**; it does not
  invent a General bucket. Public event-only services are excluded, and an event row in an
  add-on catalogue never borrows a broadcaster edition's topic, artwork or guide binding.
- Generated entries have **no guide binding**. EPG IDs are never inferred from names, and the
  previously reviewed exact bindings win unchanged. Existing reviewed aliases, languages and
  artwork also win over a generated row for the same edition.
- Release 3 keeps the eight reviewed exact-edition artwork references (seven distinct PNGs). The
  public [iptv-org logo index](https://iptv-org.github.io/api/logos.json) provided leads; the selected
  credential-free Jio/Hotstar or SunNXT distributor addresses were checked for PNG responses.
  France 24 shares its network mark across the two reviewed audio editions. The pinned database
  inputs carry no logo URLs, so this release adds no unreviewed artwork. Logo lookups are separate
  from XMLTV activation and use the isolated image loader; arbitrary XMLTV icons are not followed.
  Only public HTTPS references are in the JSON, on a fixed origin/path allowlist with no query,
  fragment or credentials. It does not rehost third-party logo files or grant redistribution
  rights; check publisher terms before adding any hosted copy.
- Public EPG.pw India and EPGShare01 India XMLTV endpoints, offered as optional presets. The app
  never downloads a feed unless the user explicitly saves it. Add-on EPG associations require that
  profile to activate the preset. Activated presets appear under **Add-on guides** in EPG Sources;
  regular standalone XMLTV sources still use the existing Android EPG importer.
  Nine EPG.pw entries have a reviewed exact-ID binding, based on public XMLTV channel labels that
  agree with the specific edition in the registry. EPGShare01 has no reviewed add-on mappings in
  this release; choosing that guide does not imply a match. Hosting, content permissions, coverage,
  and freshness are separate. Presets are third-party sources; OpenStream does not mirror any entries.
- The device joins a current guide entry by the activated profile, preset and exact case-sensitive
  XMLTV channel ID. A label alone, a populated provider guide or a similar ID from another source is
  not proof. Preset imports have their own bounded job and app-private programme snapshot: existing
  native provider and M3U guides stay unchanged. A failed refresh keeps the last usable snapshot,
  but an expired programme is never shown as current. One refresh downloads the feed once with a
  credential-free, no-redirect client; the strict streaming XMLTV path rejects DTDs/external entities,
  invalid or truncated documents, and oversized wire or expanded gzip bodies. Only programmes
  for the reviewed IDs and the bounded programme window are committed.
- Presets previously activated on an unchanged address migrate to **Add-on guides** under their
  owning profile. Choose **Re-sync** for the first isolated import if auto-refresh is off. Enabling
  automatic refresh is optional. Removing the preset revokes its jobs and private schedules.


## Other public guides

[TVEPG](https://github.com/mitthu786/tvepg) publishes combined and platform-specific XMLTV with
provider-scoped IDs (for example JioTV numeric IDs and Tata Play IDs prefixed with `ts`). Its direct combined
[XMLTV download](https://raw.githubusercontent.com/mitthu786/tvepg/main/epg.xml.gz) parsed with
1,437 channel entries and 17,689 programme entries in one sample, including multiple provider
IDs for some of the same reviewed names. The project's GPL-3.0 license does not alone establish rights to redistribute TV schedule contents.
It is a candidate for a future opt-in preset only after reviewing the upstream terms, a stable
direct URL and exact feed-edition mappings. Its playlist and catch-up examples are not used by
the app. Changing guide providers does not solve a wrong ID or missing mapping.

## Update workflow

1. Pick the public data revision and verify both CSVs against the pinned SHA-256 values. Add the
   revision and hashes to `PINNED_INPUTS` before generating. Inspect only authorized public facts.
2. Run `python3 android/tools/channel-data/generate_addon_channel_data.py` with the checked-in
   `android/tools/channel-data/reviewed-base.json` as `--base`, a monotonically higher `--release`,
   the review date and `--country IN`. The base is marked `"reviewedBase": true` and holds only the
   reviewed entries, so generated rows are never promoted into the reviewed set on the next
   release. Review the
   changed asset and `android/tools/channel-data/manifest.json`; the manifest records licence,
   revision, input/output hashes and public-only counts. Rerun the generator to confirm
   byte-identical output.
3. For a guide preset, check the public source URL, its permitted use, and compressed/expanded size,
   matching and freshness before proposing additions. Keep addresses credential-free. If a site
   moves, reviewers must verify the mapping again; changing the address does not switch a saved feed.
   Guide IDs are only ever added by an explicit reviewed binding; the generator never infers one.
4. Run the generator's synthetic tests, then the Android `AddonChannelDataTest`,
   `AddonGuideImporterTest` and `AddonPresetGuideIntegrationTest` suites. The registry parser refuses
   ambiguous alias collisions, unknown schema or category, non-ISO-639-3 language codes, duplicate
   feed/guide IDs and malformed or oversized packs. Alias normalization changes Unicode composition,
   case and whitespace only; it does not drop qualifiers or perform fuzzy matching.
5. The Android client reads at most 1 MiB from the fixed canonical GitHub HTTPS URL with a
   credential-free no-redirect client, bounded after gzip decompression. Opening either picker can
   refresh the catalogue data, throttled during the app process; it never triggers a channel scan or
   downloads XMLTV. Valid strictly newer files replace the app-private copy atomically. On failure,
   the last usable copy or APK seed remains. Roll back a bad publication by issuing its known-good
   contents at a higher release number. This build trusts the canonical GitHub repository and TLS;
   there is no separate package signature on the JSON.

A compatibility check should keep unmatched channels playable offline, avoid new per-row requests,
and distinguish number of rows described by the seed from number of rows with current guide coverage.
The pack's counts describe public/synthetic inputs only; this document makes no claim about how many
rows of any private or installed add-on catalogue match.
