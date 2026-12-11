import importlib.util
from pathlib import Path
import tempfile
import unittest
import zipfile
import xml.etree.ElementTree as ET


SCRIPT = Path(__file__).resolve().parents[1] / "override_core_brand.py"
SPEC = importlib.util.spec_from_file_location("override_core_brand", SCRIPT)
brand = importlib.util.module_from_spec(SPEC)
assert SPEC.loader is not None
SPEC.loader.exec_module(brand)

XLIFF = "urn:oasis:names:tc:xliff:document:1.2"


class OverrideCoreBrandTest(unittest.TestCase):
    def test_legacy_own_filenames_are_preserved_individually(self):
        source = "OwnTV exports owntv-backup.own and owntv-export.own; https://example.test/owntv-export.own"
        self.assertEqual(
            brand.rebrand(source),
            "OpenStream TV exports owntv-backup.own and owntv-export.own; https://example.test/owntv-export.own",
        )

    def test_only_mistranslated_download_example_is_corrected(self):
        with tempfile.TemporaryDirectory() as temp:
            aar = Path(temp) / "core.aar"
            with zipfile.ZipFile(aar, "w") as archive:
                archive.writestr(
                    "res/values-hi/values-hi.xml",
                    '''<resources>
                    <string name="companion_download_description">OwnTV (owntv-बैकअप.own); owntv-export.own</string>
                    <string name="another_backup_example">OwnTV (owntv-बैकअप.own)</string>
                    </resources>''',
                )
            root = ET.fromstring(brand.overrides(aar)[brand.RES / "values-hi" / brand.OUTPUT])
            self.assertEqual(
                root.find("string[@name='companion_download_description']").text,
                "OpenStream TV (owntv-backup.own); owntv-export.own",
            )
            self.assertEqual(
                root.find("string[@name='another_backup_example']").text,
                "OpenStream TV (owntv-बैकअप.own)",
            )

    def test_hindi_count_wording_is_count_neutral_and_keeps_xliff(self):
        with tempfile.TemporaryDirectory() as temp:
            aar = Path(temp) / "core.aar"
            with zipfile.ZipFile(aar, "w") as archive:
                archive.writestr(
                    "res/values-hi/values-hi.xml",
                    f'''<resources xmlns:xliff="{XLIFF}">
                    <plurals name="settings_help_language">
                      <item quantity="one">OwnTV की भाषा। <xliff:g id="count">%1$d</xliff:g> भाषाएँ।</item>
                      <item quantity="other">OwnTV की भाषा। <xliff:g id="count">%1$d</xliff:g> भाषाएँ।</item>
                    </plurals>
                    </resources>''',
                )
            outputs = brand.overrides(aar)
            generated = outputs[brand.RES / "values-hi" / brand.OUTPUT]
            root = ET.fromstring(generated)
            plural = root.find("plurals")
            self.assertIsNotNone(plural)
            entries = plural.findall("item")
            self.assertEqual([entry.get("quantity") for entry in entries], ["one", "other"])
            for entry in entries:
                count = entry.find(f"{{{XLIFF}}}g")
                self.assertIsNotNone(count)
                self.assertEqual(count.get("id"), "count")
                self.assertEqual(count.text, "%1$d")
                self.assertTrue(entry.text.endswith("उपलब्ध भाषाओं की संख्या: "))
                self.assertTrue(count.tail.startswith(";"))
                self.assertNotIn(" भाषाएँ", "".join(entry.itertext()))
                self.assertIn("OpenStream TV", "".join(entry.itertext()))


if __name__ == "__main__":
    unittest.main()
