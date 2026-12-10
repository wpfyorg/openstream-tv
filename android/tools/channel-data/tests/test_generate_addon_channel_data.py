"""Tests for the public-only add-on channel data generator.

Run from the repository root::

    python3 -m unittest discover -s android/tools/channel-data/tests -v
"""

from __future__ import annotations

import hashlib
import importlib.util
import json
import sys
import tempfile
import unittest
from pathlib import Path

MODULE_PATH = Path(__file__).resolve().parents[1] / "generate_addon_channel_data.py"
SPEC = importlib.util.spec_from_file_location("addon_channel_data", MODULE_PATH)
assert SPEC and SPEC.loader
generator = importlib.util.module_from_spec(SPEC)
sys.modules[SPEC.name] = generator
SPEC.loader.exec_module(generator)

REVISION = "0" * 40
CHANNELS_HEADER = "id,name,alt_names,network,owners,country,categories,is_nsfw,launched,closed,replaced_by,website"
FEEDS_HEADER = "channel,id,name,alt_names,is_main,broadcast_area,timezones,languages,format"


class GeneratorTest(unittest.TestCase):
    def setUp(self) -> None:
        self.directory = tempfile.TemporaryDirectory()
        self.root = Path(self.directory.name)
        self.channels = self.root / "channels.csv"
        self.feeds = self.root / "feeds.csv"

    def tearDown(self) -> None:
        self.directory.cleanup()

    def write(self, channel_rows, feed_rows, base=None):
        self.channels.write_text(
            CHANNELS_HEADER + "\n" + "\n".join(",".join(row) for row in channel_rows) + "\n",
            encoding="utf-8",
        )
        self.feeds.write_text(
            FEEDS_HEADER + "\n" + "\n".join(",".join(row) for row in feed_rows) + "\n",
            encoding="utf-8",
        )
        result = generator.generate(
            channels_csv=self.channels,
            feeds_csv=self.feeds,
            revision=REVISION,
            release=3,
            reviewed_on="2026-12-08",
            country="IN",
            base=base,
            expected_channels_sha256=self.sha(self.channels),
            expected_feeds_sha256=self.sha(self.feeds),
        )
        # Android rejects the whole pack when any binding names an undeclared preset.
        preset_ids = {preset["id"] for preset in result.pack["presets"]}
        for entry in result.pack["channels"]:
            self.assertLessEqual(entry.get("guide", {}).keys(), preset_ids)
        return result

    @staticmethod
    def guide_preset():
        return {
            "id": "pub-in", "name": "Public guide", "country": "IN",
            "url": "https://example.org/guide.xml.gz", "website": "https://example.org/",
        }

    @staticmethod
    def sha(path: Path) -> str:
        return hashlib.sha256(path.read_bytes()).hexdigest()

    @staticmethod
    def channel(channel_id, name, categories="news", alt="", **overrides):
        row = {
            "id": channel_id, "name": name, "alt_names": alt, "network": "", "owners": "",
            "country": "IN", "categories": categories, "is_nsfw": "FALSE", "launched": "",
            "closed": "", "replaced_by": "", "website": "",
        }
        row.update(overrides)
        return [row[key] for key in CHANNELS_HEADER.split(",")]

    @staticmethod
    def feed(channel, feed_id, name, languages="hin", alt="", is_main="FALSE"):
        return [channel, feed_id, name, alt, is_main, "c/IN", "Asia/Kolkata", languages, "576i"]

    def entries(self, result):
        return {(entry["channel"], entry["feed"]): entry for entry in result.pack["channels"]}

    def test_multi_feed_channel_only_publishes_qualified_editions(self):
        result = self.write(
            [self.channel("Example.in", "Example", "general", alt="Example TV")],
            [
                self.feed("Example.in", "SD", "SD", "eng", is_main="TRUE"),
                self.feed("Example.in", "HD", "HD", "eng"),
                self.feed("Example.in", "Plus1", "+1", "eng"),
            ],
        )
        entries = self.entries(result)
        self.assertEqual({"Example.in"}, {channel for channel, _ in entries})
        aliases = {alias for entry in entries.values() for alias in entry["aliases"]}
        self.assertIn("Example HD", aliases)
        self.assertIn("Example TV SD", aliases)
        self.assertIn("Example +1", aliases)
        self.assertNotIn("Example", aliases)
        self.assertNotIn("Example TV", aliases)
        for entry in entries.values():
            self.assertNotIn("guide", entry)
            self.assertEqual(["eng"], entry["languages"])

    def test_timeshift_hd_and_language_variants_stay_exact(self):
        result = self.write(
            [self.channel("Variant.in", "Variant")],
            [
                self.feed("Variant.in", "SD", "SD", "eng", is_main="TRUE"),
                self.feed("Variant.in", "HD", "HD", "hin"),
                self.feed("Variant.in", "Plus1", "+1", "tam"),
            ],
        )
        entries = self.entries(result)
        self.assertEqual(["eng"], entries[("Variant.in", "SD")]["languages"])
        self.assertEqual(["hin"], entries[("Variant.in", "HD")]["languages"])
        self.assertEqual(["tam"], entries[("Variant.in", "Plus1")]["languages"])
        self.assertEqual({"Variant SD"}, set(entries[("Variant.in", "SD")]["aliases"]))
        self.assertNotIn("Variant", {alias for entry in entries.values() for alias in entry["aliases"]})

    def test_duplicate_bare_brands_are_never_attached_to_one_channel(self):
        result = self.write(
            [
                self.channel("Colors.in", "Colors"),
                self.channel("AapkaColors.in", "Aapka Colors", alt="Colors"),
            ],
            [
                self.feed("Colors.in", "SD", "SD", is_main="TRUE"),
                self.feed("AapkaColors.in", "SD", "SD", is_main="TRUE"),
            ],
        )
        aliases = {alias for entry in result.pack["channels"] for alias in entry["aliases"]}
        self.assertNotIn("Colors", aliases)
        self.assertIn("Aapka Colors", aliases)

    def test_cross_edition_collisions_drop_both_sides_without_priority(self):
        result = self.write(
            [
                self.channel("Primary.in", "Alpha"),
                self.channel("Other.in", "Beta", alt="Alpha"),
            ],
            [
                self.feed("Primary.in", "SD", "SD", is_main="TRUE"),
                self.feed("Other.in", "SD", "SD", is_main="TRUE"),
            ],
        )
        aliases = {alias for entry in result.pack["channels"] for alias in entry["aliases"]}
        self.assertNotIn("Alpha", aliases)
        self.assertNotIn("Alpha SD", aliases)
        self.assertIn("Beta", aliases)
        self.assertIn("Beta SD", aliases)

    def test_qualified_collisions_are_checked_across_the_full_registry(self):
        # A foreign edition reuses the qualified label; it is not in the
        # generated scope but still owns the name in the pinned registry.
        result = self.write(
            [
                self.channel("Global.in", "Global", alt="National"),
                self.channel("Global.us", "Global", country="US"),
            ],
            [
                self.feed("Global.in", "SD", "SD", is_main="TRUE"),
                self.feed("Global.us", "SD", "SD", is_main="TRUE"),
            ],
        )
        entry = self.entries(result)[("Global.in", "SD")]
        self.assertNotIn("Global", entry["aliases"])
        self.assertNotIn("Global SD", entry["aliases"])
        self.assertIn("National", entry["aliases"])

    def test_reviewed_alias_is_the_only_cross_edition_override(self):
        base = {
            "reviewedBase": True, "schema": 1, "release": 2, "reviewedOn": "2026-12-01",
            "registryRevision": "1" * 40, "presets": [self.guide_preset()],
            "channels": [{
                "channel": "Review.in", "feed": "HD", "country": "IN", "languages": ["hin"],
                "aliases": ["Shared HD"], "guide": {"pub-in": "Exact.3"},
            }],
        }
        result = self.write(
            [
                self.channel("Review.in", "Review"),
                self.channel("Other.in", "Shared", alt="Other"),
            ],
            [
                self.feed("Review.in", "HD", "HD"),
                self.feed("Other.in", "HD", "HD"),
            ],
            base=base,
        )
        entries = self.entries(result)
        self.assertEqual(["Shared HD"], entries[("Review.in", "HD")]["aliases"])
        self.assertEqual({"pub-in": "Exact.3"}, entries[("Review.in", "HD")]["guide"])
        self.assertNotIn("Shared HD", entries[("Other.in", "HD")]["aliases"])

    def test_generated_pack_cannot_be_promoted_to_the_reviewed_base(self):
        channel_rows = [self.channel("Stable.in", "Stable")]
        feed_rows = [self.feed("Stable.in", "SD", "SD", is_main="TRUE")]
        generated = self.write(channel_rows, feed_rows)
        self.assertNotIn("reviewedBase", generated.pack)
        with self.assertRaises(generator.GenerationError):
            self.write(channel_rows, feed_rows, base=generated.pack)

    def test_language_codes_become_iso_639_3_and_never_come_from_guessing(self):
        result = self.write(
            [self.channel("Lang.in", "Lang")],
            [self.feed("Lang.in", "SD", "SD", "fre;dut;und", is_main="TRUE")],
        )
        entry = self.entries(result)[("Lang.in", "SD")]
        self.assertEqual(["fra", "nld"], entry["languages"])

    def test_categories_are_canonical_and_unknown_genres_stay_unclassified(self):
        result = self.write(
            [
                self.channel("General.in", "General", "general;public"),
                self.channel("Mystery.in", "Mystery", "interactive"),
                self.channel("Dev.in", "Dev", "religious;news"),
            ],
            [
                self.feed("General.in", "SD", "SD", is_main="TRUE"),
                self.feed("Mystery.in", "SD", "SD", is_main="TRUE"),
                self.feed("Dev.in", "SD", "SD", is_main="TRUE"),
            ],
        )
        entries = self.entries(result)
        self.assertEqual(["entertainment"], entries[("General.in", "SD")]["categories"])
        self.assertNotIn("categories", entries[("Mystery.in", "SD")])
        self.assertEqual(["devotional", "news"], entries[("Dev.in", "SD")]["categories"])
        self.assertTrue(set(entries[("Dev.in", "SD")]["categories"]) <= set(generator.CANONICAL_TOPICS))

    def test_closed_replaced_nsfw_and_event_only_public_channels_are_excluded(self):
        result = self.write(
            [
                self.channel("Open.in", "Open"),
                self.channel("Closed.in", "Closed", closed="2020-01-01"),
                self.channel("Gone.in", "Gone", replaced_by="Open.in"),
                self.channel("Adult.in", "Adult", "xxx", is_nsfw="TRUE"),
                self.channel("Events.in", "Event 1"),
                self.channel("EventFeed.in", "Event Feed"),
            ],
            [
                self.feed("Open.in", "SD", "SD", is_main="TRUE"),
                self.feed("Closed.in", "SD", "SD", is_main="TRUE"),
                self.feed("Gone.in", "SD", "SD", is_main="TRUE"),
                self.feed("Adult.in", "SD", "SD", is_main="TRUE"),
                self.feed("Events.in", "SD", "SD", is_main="TRUE"),
                self.feed("EventFeed.in", "LiveEvent", "Live Event", is_main="TRUE"),
            ],
        )
        self.assertEqual({"Open.in"}, {channel for channel, _ in self.entries(result)})
        self.assertEqual(1, result.manifest["rejectedPublicRows"]["closed"])
        self.assertEqual(1, result.manifest["rejectedPublicRows"]["replaced"])
        self.assertEqual(1, result.manifest["rejectedPublicRows"]["nsfw"])
        self.assertEqual(2, result.manifest["rejectedPublicRows"]["event"])

    def test_reviewed_exact_metadata_and_guide_bindings_win(self):
        base = {
            "reviewedBase": True, "schema": 1,
            "release": 2,
            "reviewedOn": "2026-12-01",
            "registryRevision": "1" * 40,
            "presets": [self.guide_preset()],
            "channels": [{
                "channel": "Reviewed.in", "feed": "HD", "country": "IN", "languages": ["hin"],
                "aliases": ["Reviewed HD"], "guide": {"pub-in": "Exact.1"},
                "logo": "https://jiotvimages.cdn.jio.com/dare_images/images/Reviewed.png",
            }],
        }
        result = self.write(
            [self.channel("Reviewed.in", "Reviewed Public", "movies")],
            [
                self.feed("Reviewed.in", "SD", "SD", is_main="TRUE"),
                self.feed("Reviewed.in", "HD", "HD"),
            ],
            base=base,
        )
        entries = self.entries(result)
        reviewed = entries[("Reviewed.in", "HD")]
        self.assertEqual(["hin"], reviewed["languages"])
        self.assertEqual(["Reviewed HD"], reviewed["aliases"])
        self.assertEqual({"pub-in": "Exact.1"}, reviewed["guide"])
        self.assertTrue(reviewed["logo"].endswith("Reviewed.png"))
        self.assertEqual(["movies"], reviewed["categories"])
        self.assertNotIn("guide", entries[("Reviewed.in", "SD")])

    def test_reviewed_entry_without_a_public_category_stays_unclassified(self):
        base = {
            "reviewedBase": True, "schema": 1, "release": 2, "reviewedOn": "2026-12-01", "registryRevision": "1" * 40,
            "presets": [self.guide_preset()],
            "channels": [{
                "channel": "Legacy.in", "feed": "SD", "country": "IN", "languages": ["hin"],
                "aliases": ["Legacy"], "guide": {"pub-in": "Exact.2"},
            }],
        }
        result = self.write([], [], base=base)
        entry = self.entries(result)[("Legacy.in", "SD")]
        self.assertNotIn("categories", entry)
        self.assertEqual({"pub-in": "Exact.2"}, entry["guide"])

    def test_output_is_deterministic_and_manifest_records_public_provenance(self):
        channel_rows = [self.channel("Deterministic.in", "Deterministic", "news")]
        feed_rows = [self.feed("Deterministic.in", "SD", "SD", is_main="TRUE")]
        first = self.write(channel_rows, feed_rows)
        second = self.write(channel_rows, feed_rows)
        self.assertEqual(first.text, second.text)
        self.assertEqual(first.manifest["output"]["sha256"], second.manifest["output"]["sha256"])
        self.assertEqual(first.manifest["source"]["license"], "Unlicense")
        self.assertFalse(first.manifest["policy"]["guideIdsInferred"])
        self.assertFalse(first.manifest["policy"]["languagesInferredFromScriptCountryOrTitle"])
        self.assertLessEqual(len(first.text.encode("utf-8")), generator.MAX_OUTPUT_BYTES)

    def test_unicode_normalization_collisions_reject_the_alias(self):
        result = self.write(
            [
                self.channel("Nfc.in", "Chaîne"),
                self.channel("Nfd.in", "Chai\u0302ne"),
            ],
            [
                self.feed("Nfc.in", "SD", "SD", is_main="TRUE"),
                self.feed("Nfd.in", "SD", "SD", is_main="TRUE"),
            ],
        )
        aliases = {alias for entry in result.pack["channels"] for alias in entry["aliases"]}
        self.assertNotIn(generator.alias_key("Chaîne"), {generator.alias_key(alias) for alias in aliases})

    def test_checked_in_reviewed_base_is_a_separate_public_input(self):
        base = json.loads((MODULE_PATH.parent / "reviewed-base.json").read_text(encoding="utf-8"))
        self.assertIs(base.get("reviewedBase"), True)
        self.assertEqual(1, base["schema"])
        self.assertEqual(2, base["release"])
        self.assertEqual(14, len(base["channels"]))
        self.assertEqual({"epg-pw-in", "epgshare-in"}, {preset["id"] for preset in base["presets"]})
        self.assertNotIn("source", base)

    def test_release_must_increase_over_the_reviewed_base(self):
        base = {"reviewedBase": True, "schema": 1, "release": 3, "reviewedOn": "2026-12-01",
                "registryRevision": "1" * 40, "presets": [], "channels": []}
        with self.assertRaises(generator.GenerationError):
            self.write(
                [self.channel("Stable.in", "Stable")],
                [self.feed("Stable.in", "SD", "SD", is_main="TRUE")],
                base=base,
            )

    def test_a_reviewed_entry_without_aliases_is_rejected(self):
        with self.assertRaises(generator.GenerationError):
            self.write(
                [self.channel("Silent.in", "Silent")],
                [self.feed("Silent.in", "SD", "SD", is_main="TRUE")],
                base={"reviewedBase": True, "schema": 1, "release": 2, "reviewedOn": "2026-12-01",
                      "registryRevision": "1" * 40, "presets": [],
                      "channels": [{"channel": "Reviewed.in", "feed": "SD", "country": "IN",
                                    "languages": ["hin"], "aliases": []}]},
            )


if __name__ == "__main__":
    unittest.main()
