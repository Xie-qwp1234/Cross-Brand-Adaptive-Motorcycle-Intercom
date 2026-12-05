#!/usr/bin/env python3
"""Calculate measured source-to-earpiece delays from manually reviewed WAV markers."""

import argparse
import csv
import hashlib
import json
import math
from pathlib import Path
import statistics
import wave

LIMITS_MS = {"local": 150.0, "internet": 300.0}
MIN_PHYSICAL_PAIRS = 20


def checksum(path):
    with path.open("rb") as stream:
        return hashlib.file_digest(stream, "sha256").hexdigest()


def analyze(wav_path, marker_path, route, evidence, run_id):
    with wave.open(str(wav_path), "rb") as capture:
        rate = capture.getframerate()
        frame_count = capture.getnframes()

    pairs = []
    with marker_path.open(newline="", encoding="utf-8-sig") as stream:
        markers = csv.DictReader(stream)
        if markers.fieldnames != ["source_sample", "earpiece_sample"]:
            raise ValueError("Marker header must be source_sample,earpiece_sample")
        previous_end = -1
        for row in markers:
            source = int(row["source_sample"])
            ear = int(row["earpiece_sample"])
            if not previous_end < source < ear < frame_count:
                raise ValueError(f"Line {markers.line_num} has overlapping or out-of-range positions")
            pairs.append((ear - source) * 1000 / rate)
            previous_end = ear

    if not pairs:
        raise ValueError("At least one reviewed marker pair is required")
    ordered = sorted(pairs)
    limit = LIMITS_MS[route]
    under_limit = ordered[-1] < limit
    return {
        "run_id": run_id,
        "route": route,
        "evidence": evidence,
        "sample_rate_hz": rate,
        "pairs": len(pairs),
        "limit_ms": limit,
        "p50_ms": round(statistics.median(ordered), 3),
        "p95_ms": round(ordered[math.ceil(len(ordered) * 0.95) - 1], 3),
        "max_ms": round(ordered[-1], 3),
        "sample_delays_ms": [round(delay, 3) for delay in pairs],
        "all_samples_under_limit": under_limit,
        "eligible_for_physical_review": evidence == "physical" and len(pairs) >= MIN_PHYSICAL_PAIRS,
        "wav_sha256": checksum(wav_path),
        "markers_sha256": checksum(marker_path),
    }


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("wav", type=Path, help="One uncompressed PCM WAV with both acoustic events")
    parser.add_argument("markers", type=Path, help="CSV with reviewed source and earpiece positions in samples")
    parser.add_argument("--route", choices=LIMITS_MS, required=True)
    parser.add_argument("--evidence", choices=("physical", "synthetic"), required=True)
    parser.add_argument("--run-id", required=True)
    args = parser.parse_args()
    try:
        print(json.dumps(analyze(args.wav, args.markers, args.route, args.evidence, args.run_id), indent=2))
    except (ValueError, TypeError, KeyError, OSError, EOFError, wave.Error) as error:
        parser.error(str(error))


if __name__ == "__main__":
    main()
