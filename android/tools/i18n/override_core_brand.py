#!/usr/bin/env python3
"""Generate app resource overrides for the visible brand in the pinned OwnTV Core AAR.

Only copy upstream strings whose visible text needs rebranding. Keep their translations and
format arguments intact. Do not change resource IDs, URLs, legacy file names, or explicit credit.
Run with the resolved core AAR and --check to audit the committed overlay without rewriting it.
"""
from __future__ import annotations

import argparse
from collections import defaultdict
import copy
from pathlib import Path
import re
import xml.etree.ElementTree as ET
import zipfile

RES = Path(__file__).resolve().parents[2] / "app/src/main/res"
OUTPUT = "openstream_core_brand.xml"
# Rebrand grammatical suffixes and compounds, but not file names or paths.
BRAND = re.compile(
    r"""(?<![A-Za-z0-9./@-])own[ \u00a0-]*tv(?![A-Za-z0-9/_@]|\.[A-Za-z0-9]|-[^\s<>()"'/]*[./@][A-Za-z0-9])""",
    re.IGNORECASE,
)
URL = re.compile(r"(https?://[^\s<>]+)", re.IGNORECASE)
ET.register_namespace("xliff", "urn:oasis:names:tc:xliff:document:1.2")


def rebrand(value: str | None) -> str | None:
    if not value:
        return value
    return "".join(part if i % 2 else BRAND.sub("OpenStream TV", part) for i, part in enumerate(URL.split(value)))


def localize_hindi_language_count(item: ET.Element) -> None:
    """Use count-neutral Hindi wording while retaining the upstream xliff argument."""
    placeholder = next(
        (child for child in item if child.tag == "{urn:oasis:names:tc:xliff:document:1.2}g" and child.get("id") == "count"),
        None,
    )
    if placeholder is None or placeholder.text != "%1$d":
        raise ValueError("Hindi language-count plural is missing its xliff count placeholder")
    item.text = "OpenStream TV के हर मेनू और संदेश की भाषा। उपलब्ध भाषाओं की संख्या: "
    placeholder.tail = "; जब तक आप न चुनें, टीवी की अपनी भाषा अपनाती है।"


def overrides(aar: Path) -> dict[Path, str]:
    by_locale = defaultdict(dict)
    with zipfile.ZipFile(aar) as archive:
        for member in sorted(archive.namelist()):
            if not re.fullmatch(r"res/values(?:-[^/]+)?/[^/]+\.xml", member):
                continue
            locale = RES / Path(member).parent.name
            already = {
                (item.tag, item.attrib.get("name"))
                for file in locale.glob("*.xml") if file.name != OUTPUT
                for item in ET.parse(file).getroot()
            }
            for item in ET.fromstring(archive.read(member)):
                key = item.tag, item.get("name")
                if item.tag not in ("string", "plurals", "string-array") or key in already:
                    continue
                clone = copy.deepcopy(item)
                changed = False
                if locale.name == "values-hi" and key == ("plurals", "settings_help_language"):
                    for plural_item in clone.findall("item"):
                        localize_hindi_language_count(plural_item)
                    changed = True
                if key == ("string", "companion_download_description") and clone.text:
                    # This one label references CompanionHtml's literal download attribute.
                    # Correct its translated examples without rewriting unrelated filenames.
                    example = {
                        "values-hi": "(owntv-बैकअप.own)",
                        "values-ml": "(owntv-ബാക്കപ്പ്.own)",
                    }.get(locale.name)
                    if example and example in clone.text:
                        clone.text = clone.text.replace(example, "(owntv-backup.own)")
                        changed = True
                for child in clone.iter():
                    new_text, new_tail = rebrand(child.text), rebrand(child.tail)
                    changed |= (child.text, child.tail) != (new_text, new_tail)
                    child.text, child.tail = new_text, new_tail
                if changed:
                    clone.tail = None
                    by_locale[locale][key] = "    " + ET.tostring(clone, encoding="unicode")
    return {
        locale / OUTPUT: (
            '<?xml version="1.0" encoding="utf-8"?>\n'
            '<!-- Generated from OwnTV Core (GPLv3); see override_core_brand.py. -->\n'
            '<resources>\n' + "\n".join(strings.values()) + "\n</resources>\n"
        )
        for locale, strings in by_locale.items()
    }


def main() -> None:
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("core_aar", type=Path)
    parser.add_argument("--check", action="store_true")
    args = parser.parse_args()
    outputs = overrides(args.core_aar)
    if not outputs:
        raise SystemExit("No branded core strings were found in the supplied AAR")
    if args.check:
        expected = set(outputs)
        actual = set(RES.glob(f"values*/{OUTPUT}"))
        mismatches = sorted((actual ^ expected) | {p for p in (actual & expected) if p.read_text(encoding="utf-8") != outputs[p]})
        if mismatches:
            raise SystemExit("Brand overrides need regeneration: " + ", ".join(str(p.relative_to(RES)) for p in mismatches))
    else:
        for path, content in outputs.items():
            path.parent.mkdir(parents=True, exist_ok=True)
            path.write_text(content, encoding="utf-8")
        for stale in set(RES.glob(f"values*/{OUTPUT}")) - set(outputs):
            if "Generated from OwnTV Core (GPLv3); see override_core_brand.py." in stale.read_text(encoding="utf-8"):
                stale.unlink()
    print(f"OpenStream TV overrides: {len(outputs)} resource variants")


if __name__ == "__main__":
    main()
