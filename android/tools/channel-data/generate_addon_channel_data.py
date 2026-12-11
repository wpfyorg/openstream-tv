#!/usr/bin/env python3
"""Build the portable public add-on channel metadata pack.

The only inputs are two pinned public files from ``iptv-org/database``
(``channels.csv`` and ``feeds.csv``), plus the previously reviewed pack whose
exact aliases, guide bindings and logo references must survive a rebuild.
Nothing here reads an installed add-on, a manifest, a request route, a stream
address, an account or any runtime state. The output contains public facts and
exact-name crosswalks only.

Usage (from the repository root)::

    python3 android/tools/channel-data/generate_addon_channel_data.py \
        --channels /path/to/channels.csv --feeds /path/to/feeds.csv \
        --revision 1834875e6a94259909e902d8167a670797b13352 \
        --release 3 --reviewed-on 2026-12-08 --country IN \
        --base android/app/src/main/assets/openstream/addon-channel-data.json \
        --out android/app/src/main/assets/openstream/addon-channel-data.json \
        --manifest android/tools/channel-data/manifest.json

The generated pack is deterministic for a given input revision and base pack.
See ``README.md`` next to this file for the review workflow and licence.
"""

from __future__ import annotations

import argparse
import hashlib
import json
import re
import sys
import unicodedata
from collections import defaultdict
from dataclasses import dataclass, field
from pathlib import Path
from typing import Iterable, Mapping, Sequence

SCHEMA = 2
GENERATOR = "android/tools/channel-data/generate_addon_channel_data.py"
SOURCE_NAME = "iptv-org/database"
SOURCE_LICENSE = "Unlicense"
SOURCE_LICENSE_URL = "https://github.com/iptv-org/database/blob/{revision}/LICENSE"

# Input bytes for the public data revision this repository embeds. A known
# revision is pinned by content hash so a filename alone can never stand in for
# the reviewed bytes. New revisions must be added here with their hashes in the
# same change as the regenerated pack.
PINNED_INPUTS: Mapping[str, Mapping[str, str]] = {
    "1834875e6a94259909e902d8167a670797b13352": {
        "channels": "687b6c0db97598d5b715b22043b77d7e29beb63a105103e6d563a9f920cd5b89",
        "feeds": "fdd2d6fc08b75074304700a5a0fa7abcebe726818c1c38f051da4f8fc3226434",
    },
}

MAX_INPUT_BYTES = 16 * 1024 * 1024
MAX_ROWS = 100_000
MAX_OUTPUT_BYTES = 1024 * 1024
MAX_ALIASES_PER_FEED = 24
MAX_ALIAS_CHARS = 200

CANONICAL_TOPICS = (
    "entertainment",
    "news",
    "infotainment",
    "music",
    "devotional",
    "educational",
    "lifestyle",
    "movies",
    "sports",
    "business",
    "kids",
    "shopping",
)

# iptv-org's public category vocabulary mapped onto the app's canonical topics.
# Anything absent here stays Unclassified: the generator never guesses from a
# title, a script, a country or an inferred genre.
CATEGORY_TOPICS: Mapping[str, str] = {
    "general": "entertainment",
    "entertainment": "entertainment",
    "comedy": "entertainment",
    "series": "entertainment",
    "family": "entertainment",
    "news": "news",
    "legislative": "news",
    "documentary": "infotainment",
    "science": "infotainment",
    "culture": "infotainment",
    "weather": "infotainment",
    "music": "music",
    "religious": "devotional",
    "education": "educational",
    "lifestyle": "lifestyle",
    "cooking": "lifestyle",
    "travel": "lifestyle",
    "outdoor": "lifestyle",
    "relax": "lifestyle",
    "auto": "lifestyle",
    "movies": "movies",
    "classic": "movies",
    "sports": "sports",
    "business": "business",
    "kids": "kids",
    "animation": "kids",
    "shop": "shopping",
}

# ISO 639-2/B codes that appear in public feed metadata. The app stores and
# filters ISO 639-3 only, so map them instead of publishing two vocabularies.
BIBLIOGRAPHIC_LANGUAGES: Mapping[str, str] = {
    "alb": "sqi",
    "arm": "hye",
    "baq": "eus",
    "bur": "mya",
    "chi": "zho",
    "cze": "ces",
    "dut": "nld",
    "fre": "fra",
    "geo": "kat",
    "ger": "deu",
    "gre": "ell",
    "ice": "isl",
    "mac": "mkd",
    "mao": "mri",
    "may": "msa",
    "per": "fas",
    "rum": "ron",
    "slo": "slk",
    "tib": "bod",
    "wel": "cym",
}

# Never publish an explicit "undetermined" tag as a language fact.
UNDETERMINED_LANGUAGES = frozenset({"und"})

# A public channel that only exists to carry temporary event feeds is not a
# broadcaster identity. Its rows must stay Unclassified rather than borrow a
# television channel's edition metadata.
EVENT_CHANNEL_NAME = re.compile(r"(^|\s)events?(\s|$)", re.IGNORECASE)
EVENT_FEED_TOKEN = re.compile(r"live.?event|event", re.IGNORECASE)

_SPACES = re.compile("[" + "".join(
    ["\\s", "\u00a0", "\u1680", "\u2000-\u200a", "\u2028", "\u2029", "\u202f", "\u205f", "\u3000"]
) + "]+")
_LANGUAGE = re.compile(r"^[a-z]{3}$")
_SHA256 = re.compile(r"^[0-9a-f]{64}$")
_REVISION = re.compile(r"^[0-9a-f]{40}$")
_REVIEW_DATE = re.compile(r"^[0-9]{4}-[0-9]{2}-[0-9]{2}$")
_PUBLIC_ID = re.compile(r"^[A-Za-z0-9._+-]{1,120}$")
_COUNTRY = re.compile(r"^[A-Z]{2}$")
_TOPIC = re.compile(r"^[a-z]{3,16}$")


class GenerationError(Exception):
    """Raised for unusable public inputs or an unsafe generated pack."""


@dataclass(frozen=True)
class Channel:
    id: str
    name: str
    alt_names: tuple[str, ...]
    country: str
    categories: tuple[str, ...]
    is_nsfw: bool
    closed: bool
    replaced_by: str


@dataclass(frozen=True)
class Feed:
    channel: str
    id: str
    name: str
    alt_names: tuple[str, ...]
    is_main: bool
    languages: tuple[str, ...]


@dataclass
class PublishedFeed:
    channel: str
    feed: str
    country: str
    languages: set[str]
    aliases: set[str] = field(default_factory=set)
    categories: set[str] = field(default_factory=set)


@dataclass
class BuildResult:
    pack: dict
    manifest: dict
    text: str


def sha256_bytes(data: bytes) -> str:
    return hashlib.sha256(data).hexdigest()


def _read_csv(raw: bytes, required: Sequence[str], kind: str) -> list[dict[str, str]]:
    if len(raw) > MAX_INPUT_BYTES:
        raise GenerationError(f"{kind} input exceeds {MAX_INPUT_BYTES} bytes")
    text = raw.decode("utf-8-sig")
    import csv
    import io

    reader = csv.DictReader(io.StringIO(text, newline=""))
    header = reader.fieldnames or []
    missing = [column for column in required if column not in header]
    if missing:
        raise GenerationError(f"{kind} input is missing columns: {', '.join(missing)}")
    rows: list[dict[str, str]] = []
    for index, row in enumerate(reader):
        if index >= MAX_ROWS:
            raise GenerationError(f"{kind} input exceeds {MAX_ROWS} rows")
        if None in row:
            raise GenerationError(f"{kind} input has a row with extra fields")
        rows.append({key: (value or "") for key, value in row.items()})
    return rows


def _split_names(value: str) -> tuple[str, ...]:
    return tuple(part.strip() for part in value.split(";") if part.strip())


def _clean(value: str) -> str:
    return unicodedata.normalize("NFC", value).strip()


def alias_key(value: str) -> str:
    """The exact-match key the Android client computes: NFC, whitespace, case."""
    normal = _SPACES.sub(" ", unicodedata.normalize("NFC", value)).strip()
    return normal.lower()


def normalize_language(code: str) -> str | None:
    code = code.strip().lower()
    if not _LANGUAGE.fullmatch(code):
        return None
    code = BIBLIOGRAPHIC_LANGUAGES.get(code, code)
    if code in UNDETERMINED_LANGUAGES:
        return None
    return code


def topics_for(categories: Iterable[str]) -> set[str]:
    topics: set[str] = set()
    for category in categories:
        topic = CATEGORY_TOPICS.get(category.strip().lower())
        if topic is not None:
            topics.add(topic)
    return topics


def _is_event_channel(channel: Channel, feeds: Sequence[Feed]) -> bool:
    if EVENT_CHANNEL_NAME.search(channel.name):
        return True
    if not feeds:
        return False
    return all(
        EVENT_FEED_TOKEN.search(feed.id) or EVENT_FEED_TOKEN.search(feed.name)
        for feed in feeds
    )


def _load_channels(rows: Sequence[dict[str, str]]) -> dict[str, Channel]:
    channels: dict[str, Channel] = {}
    for row in rows:
        channel_id = row["id"].strip()
        if not _PUBLIC_ID.fullmatch(channel_id):
            raise GenerationError("public channel id is not a portable identifier")
        if channel_id in channels:
            raise GenerationError(f"duplicate public channel id: {channel_id}")
        name = _clean(row["name"])
        if not name or len(name) > MAX_ALIAS_CHARS:
            raise GenerationError(f"public channel {channel_id} has unusable name")
        country = row["country"].strip()
        if not _COUNTRY.fullmatch(country):
            raise GenerationError(f"public channel {channel_id} has unusable country")
        channels[channel_id] = Channel(
            id=channel_id,
            name=name,
            alt_names=_split_names(row["alt_names"]),
            country=country,
            categories=_split_names(row["categories"]),
            is_nsfw=row["is_nsfw"].strip().upper() == "TRUE",
            closed=bool(row["closed"].strip()),
            replaced_by=row["replaced_by"].strip(),
        )
    return channels


def _load_feeds(rows: Sequence[dict[str, str]]) -> dict[str, list[Feed]]:
    feeds: dict[str, list[Feed]] = defaultdict(list)
    seen: set[tuple[str, str]] = set()
    for row in rows:
        channel = row["channel"].strip()
        feed_id = row["id"].strip()
        if not _PUBLIC_ID.fullmatch(feed_id):
            raise GenerationError("public feed id is not a portable identifier")
        if (channel, feed_id) in seen:
            raise GenerationError("duplicate public feed")
        seen.add((channel, feed_id))
        name = _clean(row["name"])
        if not name or len(name) > MAX_ALIAS_CHARS:
            raise GenerationError("public feed has unusable name")
        languages: set[str] = set()
        for code in _split_names(row["languages"]):
            normalized = normalize_language(code)
            if normalized is not None:
                languages.add(normalized)
        feeds[channel].append(
            Feed(
                channel=channel,
                id=feed_id,
                name=name,
                alt_names=_split_names(row["alt_names"]),
                is_main=row["is_main"].strip().upper() == "TRUE",
                languages=tuple(sorted(languages)),
            )
        )
    return feeds


def _alias_candidates(channel: Channel, feed: Feed, single_feed: bool) -> set[str]:
    """Exact labels that identify this one public feed edition.

    A bare channel name is only an edition when the channel has exactly one
    public feed. Multi-feed channels must carry a qualifier on every alias, so
    "Aaj Tak" can never stand for the SD or HD edition, and a bare brand is not
    guessed into either. Alternative titles are public labels, never stripped
    of their qualifiers.
    """
    base_names = [channel.name, *channel.alt_names]
    candidates: set[str] = set()
    if single_feed:
        candidates.update(base_names)
    qualifiers = [feed.name]
    if feed.id != feed.name:
        qualifiers.append(feed.id)
    for qualifier in qualifiers:
        if not qualifier.strip():
            continue
        for name in base_names:
            candidates.add(f"{name} {qualifier}".strip())
    for alt in feed.alt_names:
        candidates.add(f"{channel.name} {alt}".strip())
    return {_clean(alias) for alias in candidates if alias.strip()}


def _usable_alias(alias: str) -> bool:
    if not alias or alias != alias.strip() or len(alias) > MAX_ALIAS_CHARS:
        return False
    if any(unicodedata.category(char) in {"Cc", "Cf"} for char in alias):
        return False
    key = alias_key(alias)
    if not key or len(key) < 2 or not any(char.isalnum() for char in key):
        return False
    # A one- or two-character single token is too weak to assert an exact
    # edition; leave the row Unclassified instead.
    if len(key.split()) == 1 and len(key) < 3:
        return False
    return True


def _brand_owners(channels: Mapping[str, Channel]) -> dict[str, set[str]]:
    """Every public channel name or alternate title is a reserved bare brand.

    A bare title may only become an alias for the channel that owns it. A title
    shared by two channels (for example a rebrand still listed on both) is never
    published, even when one of those channels currently has several feeds and
    therefore contributes no bare alias of its own. Otherwise "Colors" could be
    silently attached to a different channel that merely lists it as an alias.
    """
    owners: dict[str, set[str]] = defaultdict(set)
    for channel in channels.values():
        for name in (channel.name, *channel.alt_names):
            key = alias_key(name)
            if key:
                owners[key].add(channel.id)
    return owners


def _publish_candidates(
    candidates_by_feed: Mapping[tuple[str, str], set[str]],
    targets: Sequence[tuple[str, str]],
    brand_owners: Mapping[str, set[str]],
    reviewed_keys: Mapping[str, tuple[str, str]],
) -> dict[tuple[str, str], set[str]]:
    """Publish only labels that exactly one public feed edition claims.

    Claims are collected over the whole pinned registry, not only the generated
    country, so a qualified regional edition abroad still blocks a reused label
    at home. Every cross-edition collision is dropped for all candidates; the
    only exception is an explicitly reviewed alias, which is removed from the
    generated claims and remains owned by its reviewed entry.
    """
    owners: dict[str, set[tuple[str, str]]] = defaultdict(set)
    for identity, candidates in candidates_by_feed.items():
        for alias in candidates:
            if _usable_alias(alias):
                owners[alias_key(alias)].add(identity)
    published: dict[tuple[str, str], set[str]] = {}
    for identity in targets:
        kept: set[str] = set()
        kept_keys: set[str] = set()
        for alias in candidates_by_feed[identity]:
            key = alias_key(alias)
            if key in reviewed_keys or key in kept_keys or not _usable_alias(alias):
                continue
            if owners.get(key) != {identity}:
                continue
            brand = brand_owners.get(key)
            if brand is not None and brand != {identity[0]}:
                continue
            kept_keys.add(key)
            kept.add(alias)
        if len(kept) > MAX_ALIASES_PER_FEED:
            raise GenerationError("a public feed produced too many aliases")
        published[identity] = kept
    return published


def _reviewed_entries(base: Mapping | None) -> tuple[list[dict], dict | None]:
    """Keep the separately checked-in reviewed base verbatim apart from topics.

    The base is deliberately not the previous generated pack. A pack that was
    generated once must never be promoted wholesale into the reviewed set on the
    next release, or every automatically produced row would become permanent
    reviewed metadata and stop tracking the public revision.
    """
    if base is None:
        return [], None
    if not isinstance(base, dict):
        raise GenerationError("base pack is not an object")
    if base.get("reviewedBase") is not True:
        raise GenerationError("base pack is not a reviewed-base input")
    schema = base.get("schema")
    if schema not in (1, SCHEMA):
        raise GenerationError("base pack schema is not supported")
    channels = base.get("channels")
    if not isinstance(channels, list):
        raise GenerationError("base pack has no channels")
    return [dict(entry) for entry in channels if isinstance(entry, dict)], base


def _reviewed_alias_keys(entries: Sequence[Mapping]) -> dict[str, tuple[str, str]]:
    keys: dict[str, tuple[str, str]] = {}
    for entry in entries:
        identity = (str(entry.get("channel", "")), str(entry.get("feed", "")))
        aliases = entry.get("aliases")
        if not isinstance(aliases, list):
            continue
        for alias in aliases:
            if not isinstance(alias, str):
                continue
            key = alias_key(alias)
            if key in keys and keys[key] != identity:
                raise GenerationError("reviewed pack already has an ambiguous alias")
            keys[key] = identity
    return keys


def generate(
    channels_csv: Path,
    feeds_csv: Path,
    revision: str,
    release: int,
    reviewed_on: str,
    country: str,
    base: Mapping | None = None,
    base_sha256: str | None = None,
    expected_channels_sha256: str | None = None,
    expected_feeds_sha256: str | None = None,
) -> BuildResult:
    """Build one deterministic pack from public inputs only."""
    if not _REVISION.fullmatch(revision):
        raise GenerationError("source revision must be a 40-character lowercase hex commit")
    if release <= 0:
        raise GenerationError("release must be positive")
    if not _REVIEW_DATE.fullmatch(reviewed_on):
        raise GenerationError("reviewed-on must be YYYY-MM-DD")
    if not _COUNTRY.fullmatch(country):
        raise GenerationError("country must be an ISO 3166-1 alpha-2 code")

    channels_raw = channels_csv.read_bytes() if channels_csv.is_file() else None
    feeds_raw = feeds_csv.read_bytes() if feeds_csv.is_file() else None
    if channels_raw is None:
        raise GenerationError(f"missing public channels input: {channels_csv}")
    if feeds_raw is None:
        raise GenerationError(f"missing public feeds input: {feeds_csv}")
    channels_sha = sha256_bytes(channels_raw)
    feeds_sha = sha256_bytes(feeds_raw)
    pinned = PINNED_INPUTS.get(revision)
    if pinned is not None:
        expected_channels_sha256 = pinned["channels"]
        expected_feeds_sha256 = pinned["feeds"]
    if expected_channels_sha256 is not None and channels_sha != expected_channels_sha256:
        raise GenerationError("channels.csv does not match the pinned public revision")
    if expected_feeds_sha256 is not None and feeds_sha != expected_feeds_sha256:
        raise GenerationError("feeds.csv does not match the pinned public revision")
    if pinned is None and (expected_channels_sha256 is None or expected_feeds_sha256 is None):
        raise GenerationError("an unpinned revision needs both input SHA-256 values")

    channels = _load_channels(_read_csv(
        channels_raw,
        ("id", "name", "alt_names", "country", "categories", "is_nsfw", "closed", "replaced_by"),
        "channels",
    ))
    feeds_by_channel = _load_feeds(_read_csv(
        feeds_raw,
        ("channel", "id", "name", "alt_names", "is_main", "languages"),
        "feeds",
    ))

    reviewed, base_pack = _reviewed_entries(base)
    if base_pack is not None:
        base_release = base_pack.get("release")
        if not isinstance(base_release, int) or release <= base_release:
            raise GenerationError("release must be higher than the base pack release")
    reviewed_keys = _reviewed_alias_keys(reviewed)
    reviewed_identities = {(str(entry.get("channel", "")), str(entry.get("feed", ""))) for entry in reviewed}

    published: dict[tuple[str, str], PublishedFeed] = {}
    # Claims cover the whole pinned registry so a qualified label reused by a
    # foreign edition cannot slip through just because that country is not in
    # this release's generated scope.
    candidates_by_feed: dict[tuple[str, str], set[str]] = {}
    targets: list[tuple[str, str]] = []
    rejected = {"closed": 0, "replaced": 0, "nsfw": 0, "event": 0, "noFeeds": 0}
    for channel in sorted(channels.values(), key=lambda item: item.id):
        in_scope = channel.country == country
        if channel.closed:
            if in_scope:
                rejected["closed"] += 1
            continue
        if channel.replaced_by:
            if in_scope:
                rejected["replaced"] += 1
            continue
        if channel.is_nsfw or any(c.strip().lower() == "xxx" for c in channel.categories):
            if in_scope:
                rejected["nsfw"] += 1
            continue
        feeds = feeds_by_channel.get(channel.id, [])
        if not feeds:
            if in_scope:
                rejected["noFeeds"] += 1
            continue
        if _is_event_channel(channel, feeds):
            if in_scope:
                rejected["event"] += 1
            continue
        single_feed = len(feeds) == 1
        topics = topics_for(channel.categories)
        for feed in sorted(feeds, key=lambda item: item.id):
            identity = (channel.id, feed.id)
            candidates_by_feed[identity] = _alias_candidates(channel, feed, single_feed)
            if not in_scope or identity in reviewed_identities:
                continue
            published[identity] = PublishedFeed(
                channel=channel.id,
                feed=feed.id,
                country=channel.country,
                languages=set(feed.languages),
                categories=topics,
            )
            targets.append(identity)

    published_aliases = _publish_candidates(
        candidates_by_feed, sorted(targets), _brand_owners(channels), reviewed_keys,
    )

    entries: list[dict] = []
    for identity in sorted(published):
        value = published[identity]
        aliases = {
            alias for alias in published_aliases[identity]
            if alias_key(alias) not in reviewed_keys
        }
        if not aliases:
            continue
        entry: dict = {
            "channel": value.channel,
            "feed": value.feed,
            "country": value.country,
            "languages": sorted(value.languages),
            "aliases": sorted(aliases, key=lambda item: (alias_key(item), item)),
        }
        if value.categories:
            entry["categories"] = sorted(value.categories)
        entries.append(entry)

    # Reviewed entries win exactly: their aliases, guide bindings, artwork and
    # language set are copied without inference. Categories are additive public
    # facts only when the reviewed edition still exists in the pinned revision.
    for entry in reviewed:
        identity = (str(entry.get("channel", "")), str(entry.get("feed", "")))
        channel = channels.get(identity[0])
        topics = topics_for(channel.categories) if channel is not None else set()
        if topics and "categories" not in entry:
            entry["categories"] = sorted(topics)
    if reviewed:
        entries.extend(reviewed)

    # Re-check the complete pack, reviewed entries included: an alias may be
    # claimed by exactly one identity, and no generated entry may borrow a guide
    # binding or an EPG identifier.
    owners: dict[str, tuple[str, str]] = {}
    for entry in entries:
        identity = (entry["channel"], entry["feed"])
        if identity != (str(entry["channel"]), str(entry["feed"])):
            raise GenerationError("entry identity must be strings")
        aliases = entry.get("aliases") or []
        if not aliases:
            raise GenerationError("entry has no aliases")
        for alias in aliases:
            key = alias_key(alias)
            previous = owners.get(key)
            if previous is not None and previous != identity:
                raise GenerationError("ambiguous alias after merge")
            owners[key] = identity

    presets = (base_pack or {}).get("presets", [])
    if not isinstance(presets, list):
        raise GenerationError("base pack presets are not a list")
    pack = {
        "schema": SCHEMA,
        "release": release,
        "reviewedOn": reviewed_on,
        "registryRevision": revision,
        "source": {
            "name": SOURCE_NAME,
            "revision": revision,
            "license": SOURCE_LICENSE,
            "channelsSha256": channels_sha,
            "feedsSha256": feeds_sha,
        },
        "presets": presets,
        "channels": sorted(
            entries,
            key=lambda entry: (entry["channel"], entry["feed"]),
        ),
    }
    text = json.dumps(pack, ensure_ascii=False, separators=(",", ":"), sort_keys=False) + "\n"
    encoded = text.encode("utf-8")
    if len(encoded) > MAX_OUTPUT_BYTES:
        raise GenerationError(
            f"generated pack is {len(encoded)} bytes, over the {MAX_OUTPUT_BYTES}-byte ceiling"
        )

    alias_count = sum(len(entry.get("aliases", [])) for entry in entries)
    with_languages = sum(1 for entry in entries if entry.get("languages"))
    with_categories = sum(1 for entry in entries if entry.get("categories"))
    manifest = {
        "schema": SCHEMA,
        "release": release,
        "reviewedOn": reviewed_on,
        "generatedBy": GENERATOR,
        "scope": {"country": country, "reviewedEntriesPreserved": len(reviewed)},
        "source": {
            "name": SOURCE_NAME,
            "revision": revision,
            "license": SOURCE_LICENSE,
            "licenseUrl": SOURCE_LICENSE_URL.format(revision=revision),
            "channels": {"file": "channels.csv", "sha256": channels_sha},
            "feeds": {"file": "feeds.csv", "sha256": feeds_sha},
        },
        "output": {
            "path": "android/app/src/main/assets/openstream/addon-channel-data.json",
            "sha256": sha256_bytes(encoded),
            "bytes": len(encoded),
        },
        "counts": {
            "feeds": len(entries),
            "generatedFeeds": len(entries) - len(reviewed),
            "reviewedFeeds": len(reviewed),
            "aliases": alias_count,
            "withIso639_3Languages": with_languages,
            "withCanonicalCategories": with_categories,
        },
        "rejectedPublicRows": rejected,
        "policy": {
            "guideIdsInferred": False,
            "languagesInferredFromScriptCountryOrTitle": False,
            "ambiguousAliasesPublished": False,
            "crossEditionCollisionsDropped": True,
            "logoBinariesMirrored": False,
        },
    }
    manifest["reviewedBase"] = {"entries": len(reviewed)}
    if base_sha256 is not None:
        manifest["reviewedBase"]["sha256"] = base_sha256
    return BuildResult(pack=pack, manifest=manifest, text=text)


def _write(path: Path, text: str) -> None:
    path.parent.mkdir(parents=True, exist_ok=True)
    path.write_text(text, encoding="utf-8")


def main(argv: Sequence[str] | None = None) -> int:
    parser = argparse.ArgumentParser(description=__doc__.splitlines()[0])
    parser.add_argument("--channels", required=True, type=Path)
    parser.add_argument("--feeds", required=True, type=Path)
    parser.add_argument("--revision", required=True)
    parser.add_argument("--release", required=True, type=int)
    parser.add_argument("--reviewed-on", required=True)
    parser.add_argument("--country", default="IN")
    parser.add_argument("--base", type=Path)
    parser.add_argument("--out", required=True, type=Path)
    parser.add_argument("--manifest", required=True, type=Path)
    parser.add_argument("--channels-sha256")
    parser.add_argument("--feeds-sha256")
    args = parser.parse_args(argv)

    base = json.loads(args.base.read_text(encoding="utf-8")) if args.base else None
    base_sha256 = sha256_bytes(args.base.read_bytes()) if args.base else None
    try:
        result = generate(
            channels_csv=args.channels,
            feeds_csv=args.feeds,
            revision=args.revision,
            release=args.release,
            reviewed_on=args.reviewed_on,
            country=args.country,
            base=base,
            base_sha256=base_sha256,
            expected_channels_sha256=args.channels_sha256,
            expected_feeds_sha256=args.feeds_sha256,
        )
    except GenerationError as error:
        print(f"error: {error}", file=sys.stderr)
        return 2
    manifest_text = json.dumps(result.manifest, ensure_ascii=False, indent=2) + "\n"
    _write(args.out, result.text)
    _write(args.manifest, manifest_text)
    print(
        "wrote {feeds} feeds / {aliases} aliases / {bytes} bytes".format(
            feeds=result.manifest["counts"]["feeds"],
            aliases=result.manifest["counts"]["aliases"],
            bytes=result.manifest["output"]["bytes"],
        )
    )
    return 0


if __name__ == "__main__":
    raise SystemExit(main())
