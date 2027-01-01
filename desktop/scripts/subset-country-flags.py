"""Regenerate the bundled subset: python subset-country-flags.py path/to/nativeruntime-dist-compat-1.0.12.jar.

Requires fontTools==4.61.1 for regeneration only, not for building or running Ozero.
"""
import hashlib
from io import BytesIO
from pathlib import Path
import sys
from zipfile import ZipFile

from fontTools import subset
from fontTools.ttLib import TTFont


def main(archive, destination):
    with ZipFile(archive) as source:
        original = source.read("fonts/NotoColorEmoji.ttf")
    if hashlib.sha256(original).hexdigest() != "95c7bb08ea642d97e964bd72ef0bc48ec009f1efe667ce7f8c51d7f691570f90":
        raise ValueError("Unexpected NotoColorEmoji.ttf from Android")
    options = subset.Options()
    options.glyph_names = True
    options.name_IDs = ["*"]
    options.name_legacy = True
    options.name_languages = ["*"]
    font = TTFont(BytesIO(original), recalcTimestamp=False)
    subsetter = subset.Subsetter(options)
    subsetter.populate(unicodes=[*range(0x1F1E6, 0x1F200), 0x1F3F3])
    subsetter.subset(font)
    names = {1: "Ozero Country Flags", 3: "Ozero Country Flags 2.018", 4: "Ozero Country Flags",
             6: "OzeroCountryFlags", 16: "Ozero Country Flags", 17: "Regular"}
    for record in font["name"].names:
        if record.nameID in names:
            record.string = names[record.nameID].encode(record.getEncoding())
    font.save(destination)


if __name__ == "__main__":
    main(sys.argv[1], Path(__file__).resolve().parents[1] / "src/main/resources/fonts/OzeroCountryFlags.ttf")
