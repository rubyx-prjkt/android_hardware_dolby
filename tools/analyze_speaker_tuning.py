#!/usr/bin/env python3
"""Report per-channel speaker calibration from Dolby DAX XML.

The app's GEQ is stereo-linked, while the stock speaker optimizer contains
per-channel gains stored in Q4 fixed-point (1/16 dB) units. This tool exposes
L/R differences and the averaged response so future speaker tuning can be
checked against the actual device calibration.
"""

import argparse
import xml.etree.ElementTree as ET
from pathlib import Path

DEFAULT_DAX = (
    Path(__file__).resolve().parent.parent
    / "proprietary/vendor/etc/dolby/dax-default.xml"
)
# Dolby DAX XML stores audio-optimizer-bands gains in Q4 fixed-point (1/16 dB).
DAX_Q4_SCALE = 16


def tuning_by_name(root, name):
    for tuning in root.findall("tuning"):
        if tuning.get("name") == name:
            return tuning
    raise SystemExit(f"tuning '{name}' not found")


def print_tuning(root, name):
    tuning = tuning_by_name(root, name)
    print(f"\n{name} (endpoint={tuning.get('endpoint_type')}, "
          f"orientation={tuning.get('orientation')})")
    print(f"{'Hz':>6} {'L dB':>8} {'R dB':>8} {'avg dB':>8} {'L-R dB':>8}")
    max_asymmetry = 0
    for band in tuning.findall(".//band_optimizer"):
        freq = int(band.get("frequency"))
        left = int(band.get("gain_left"))
        right = int(band.get("gain_right"))
        asymmetry = abs(left - right)
        max_asymmetry = max(max_asymmetry, asymmetry)
        print(
            f"{freq:6d} {left / DAX_Q4_SCALE:8.1f} {right / DAX_Q4_SCALE:8.1f} "
            f"{(left + right) / (2 * DAX_Q4_SCALE):8.1f} {(left - right) / DAX_Q4_SCALE:8.1f}"
        )
    print(f"max L/R asymmetry: {max_asymmetry / DAX_Q4_SCALE:.1f} dB")


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument(
        "dax_xml",
        nargs="?",
        default=str(DEFAULT_DAX),
        help=f"DAX XML path (default: {DEFAULT_DAX})",
    )
    args = parser.parse_args()
    root = ET.parse(args.dax_xml).getroot()
    for name in ("speaker_landscape", "speaker_portrait"):
        print_tuning(root, name)


if __name__ == "__main__":
    main()
