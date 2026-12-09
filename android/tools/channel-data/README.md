# Public add-on channel metadata

This directory builds `android/app/src/main/assets/openstream/addon-channel-data.json`,
the offline seed and update payload for exact public channel metadata in the
native add-on Live TV projection. It replaces hand-maintained public rows with a
reproducible generator over two pinned files from
[iptv-org/database](https://github.com/iptv-org/database).

Nothing in this directory reads an installed add-on, a manifest, a request
route, a stream address, an account, a playlist URL or any runtime state. The
only inputs are the public CSVs below, the separately checked-in reviewed base,
and the review date/release chosen for the publication.

## Licence and provenance

- Source: `iptv-org/database`, public data repository.
- Pinned revision: `1834875e6a94259909e902d8167a670797b13352`.
- Licence: [Unlicense](https://github.com/iptv-org/database/blob/1834875e6a94259909e902d8167a670797b13352/LICENSE)
  (public-domain dedication), verified at that revision on 2026-12-08.
- Inputs are pinned by SHA-256, not only by filename:

  | file | SHA-256 |
  | --- | --- |
  | `channels.csv` | `687b6c0db97598d5b715b22043b77d7e29beb63a105103e6d563a9f920cd5b89` |
  | `feeds.csv` | `fdd2d6fc08b75074304700a5a0fa7abcebe726818c1c38f051da4f8fc3226434` |

  The generator refuses a known revision whose bytes do not match these hashes.
  A new revision must be added to `PINNED_INPUTS` in the same change as the
  regenerated pack and `manifest.json`.
- The pack contains public facts and crosswalks only: the iptv-org channel/feed
  IDs, channel name, country, category vocabulary, feed languages, edition
  qualifiers and exact aliases.
- The app does not mirror logo binaries. The eight existing reviewed artwork
  references are preserved exactly (seven distinct PNGs on approved public
  distributor CDNs); the pinned database inputs contain no logo URLs, so this
  release adds no unreviewed artwork. The Android parser keeps a fixed
  origin/path allowlist and refuses query strings, credentials, fragments,
  non-HTTPS and unapproved hosts. No copyrighted image is copied into the
  repository or APK.

`manifest.json` records the input hashes, licence, output hash and counts for
every build. Counts describe the public/synthetic inputs only; this project does
not claim how many rows of any private or installed catalogue match.

## What is generated

- Scope: `--country IN` picks India's public channel rows. The separately
  checked-in `reviewed-base.json` (marked `"reviewedBase": true`) carries the
  14 previously reviewed entries, including the two France 24 editions outside
  that scope. The generator refuses a base that is not marked as a reviewed
  input, so a previously generated pack can never be promoted wholesale into
  the reviewed set on the next release.
- Excluded: closed or replaced channels, NSFW channels, and public event-only
  services. Public event feeds are not broadcaster identities, so their rows
  stay Unclassified instead of borrowing a television edition.
- One entry per **feed edition** (`channel`, `feed`), not per brand. A channel
  with several feeds only publishes qualified aliases (`Aaj Tak HD`,
  `Aaj Tak SD`, `Aaj Tak +1`). The bare brand is never guessed into one
  edition.
- Aliases are exact after NFC normalization, whitespace collapse and lowercase
  — the same key the Android client computes. Claims are collected over the
  whole pinned registry, not only India: a bare or qualified label claimed by
  two feed editions is dropped for both, even when the reused edition is
  regional or in another country. There is no display-priority winner. The only
  exception is an alias already listed in the reviewed base; a reviewed alias
  wins and the generated candidates for that key are dropped. A bare title that
  is the name or alternate title of more than one public channel is never
  published.
- Languages come only from the feed's public `languages`. ISO 639-2/B codes
  (`fre`, `dut`, ...) are converted to ISO 639-3 (`fra`, `nld`, ...); `und` is
  dropped. No language is inferred from script, country or title.
- Categories are the canonical app vocabulary: Entertainment, News,
  Infotainment, Music, Devotional, Educational, Lifestyle, Movies, Sports,
  Business, Kids, Shopping. Unknown public genres, including a channel with no
  category, stay Unclassified. `general` maps to Entertainment.
- Generated entries never carry a guide binding. EPG IDs are not inferred from
  a name; only the previously reviewed exact bindings survive.
- Reviewed entries win: their language set, aliases, guide IDs and logo are
  copied verbatim. A reviewed edition that still exists publicly gains public
  categories only if none were reviewed.

## Build

Run from the repository root. The raw CSVs are public files; keep them outside
the repository (a scratch directory is fine) and do not commit them. The
reviewed base is a checked-in public input, not the previous generated pack, so
this command reproduces both files from a clean checkout.

```sh
python3 android/tools/channel-data/generate_addon_channel_data.py \
  --channels /path/to/channels.csv \
  --feeds /path/to/feeds.csv \
  --revision 1834875e6a94259909e902d8167a670797b13352 \
  --release 3 --reviewed-on 2026-12-08 --country IN \
  --base android/tools/channel-data/reviewed-base.json \
  --out android/app/src/main/assets/openstream/addon-channel-data.json \
  --manifest android/tools/channel-data/manifest.json
```

The manifest records the reviewed base SHA-256 as well as the input and output
hashes. The output is deterministic for one input revision and reviewed base.
The pack is
compact JSON and must stay at or below 1 MiB (`MAX_OUTPUT_BYTES`), the same
ceiling the Android parser enforces. Tests synthesize their own tiny CSV
fixtures and never read a device, cache or private artifact:

```sh
python3 -m unittest discover -s android/tools/channel-data/tests -v
```

Regenerating changes the asset, `manifest.json` and the release number. Bump
`--release` monotonically — the Android client only accepts a strictly higher
release and keeps the last good copy on any failure.

## Update path

The app reads the bundled asset first. On the add-on/guide surfaces it may fetch
`https://raw.githubusercontent.com/wpfyorg/openstream-tv/main/android/app/src/main/assets/openstream/addon-channel-data.json`
with the shared catalogue reader: fixed canonical repository URL over TLS, no
redirects, credential-free, a bounded deadline and a 1 MiB decoded body
(OkHttp's transparent gzip is bounded after decompression). The local atomic
last-good copy is replaced only by a valid pack with a higher release. Malformed,
oversized, unknown-schema or stale packs are ignored. Local or bundled gzip
framing is inflated with the same 1 MiB expanded ceiling.
