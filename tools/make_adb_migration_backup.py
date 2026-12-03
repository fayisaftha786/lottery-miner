#!/usr/bin/env python3
"""Create a Lottery Miner v2.5 backup from files exported with Android 'run-as'.

This tool never connects to a device and never reads a wallet key. Export the
three inputs yourself from an installed, debuggable app using authorized ADB.
The Android app still replays and validates the imported header journal.
"""
from __future__ import annotations

import argparse
import hashlib
import json
import math
import sys
import time
import xml.etree.ElementTree as ET
import zipfile
from pathlib import Path
from typing import Any

PACKAGE_NAME = "com.lottery.miner"
HEADER_BYTES = 80
MAX_HEADERS = 1_500_000
MAX_HEADER_BYTES = HEADER_BYTES * MAX_HEADERS
MAX_JSON_BYTES = 2 * 1024 * 1024

CONFIG_KEYS = {
    "address", "host", "port", "threads", "maxTemp", "maxBatt",
    "lastBenchmarkHps", "lastBenchmarkHashes", "lastBenchmarkElapsedMillis",
    "lastBenchmarkHardwareSha", "lastBenchmarkAtMillis",
    "lastMultiCoreBenchmarkHps", "lastMultiCoreBenchmarkWorkers",
    "lastMultiCoreBenchmarkMeasurements", "lastMultiCoreBenchmarkHardwareSha",
    "lastMultiCoreBenchmarkAtMillis", "miningPowerWatts", "electricityTariff",
    "poolFeePercent",
}


def parse_android_preferences(path: Path | None) -> dict[str, Any]:
    if path is None:
        return {}
    raw = path.read_bytes()
    if len(raw) > MAX_JSON_BYTES:
        raise ValueError(f"Preferences XML is too large: {path}")
    upper = raw.upper()
    if b"<!ENTITY" in upper:
        raise ValueError("XML entity declarations are not accepted")
    root = ET.fromstring(raw)
    if root.tag != "map":
        raise ValueError(f"Unexpected SharedPreferences root: {root.tag}")

    values: dict[str, Any] = {}
    for node in root:
        key = node.attrib.get("name")
        if not key or key not in CONFIG_KEYS:
            continue
        tag = node.tag
        text = node.text or ""
        if tag == "string":
            item = {"key": key, "type": "string", "value": text}
        elif tag == "int":
            item = {"key": key, "type": "int", "value": int(node.attrib["value"])}
        elif tag == "long":
            item = {"key": key, "type": "long", "value": int(node.attrib["value"])}
        elif tag == "float":
            value = float(node.attrib["value"])
            if not math.isfinite(value):
                raise ValueError(f"Non-finite setting: {key}")
            item = {"key": key, "type": "float", "value": value}
        elif tag == "boolean":
            raw_bool = node.attrib["value"].lower()
            if raw_bool not in {"true", "false"}:
                raise ValueError(f"Invalid boolean setting: {key}")
            item = {"key": key, "type": "boolean", "value": raw_bool == "true"}
        elif tag == "set":
            item = {
                "key": key,
                "type": "string_set",
                "value": [child.text or "" for child in node if child.tag == "string"],
            }
        else:
            raise ValueError(f"Unsupported SharedPreferences type for {key}: {tag}")
        values[key] = item

    # Reject impossible safety settings before creating an archive.
    if "threads" in values:
        v = values["threads"]["value"]
        if not isinstance(v, int) or not 1 <= v <= 8:
            raise ValueError("Saved CPU worker count is outside 1..8")
    if "maxBatt" in values:
        v = values["maxBatt"]["value"]
        if not isinstance(v, int) or not 10 <= v <= 100:
            raise ValueError("Saved battery limit is outside 10..100")
    if "maxTemp" in values:
        v = float(values["maxTemp"]["value"])
        if not 30.0 <= v <= 45.0:
            raise ValueError("Saved temperature limit is outside 30..45 C")
    return {"preferences": [values[k] for k in sorted(values)]}


def parse_payout_preferences(path: Path | None) -> str:
    if path is None:
        return "[]"
    raw = path.read_bytes()
    if len(raw) > MAX_JSON_BYTES:
        raise ValueError("Payout preferences XML is too large")
    if b"<!ENTITY" in raw.upper():
        raise ValueError("XML entity declarations are not accepted")
    root = ET.fromstring(raw)
    if root.tag != "map":
        raise ValueError("Unexpected payout SharedPreferences root")
    records_raw = "[]"
    for node in root:
        if node.attrib.get("name") == "records":
            if node.tag != "string":
                raise ValueError("Payout records preference is not a string")
            records_raw = node.text or "[]"
            break
    records = json.loads(records_raw)
    if not isinstance(records, list) or len(records) > 100:
        raise ValueError("Payout history must be a JSON array with at most 100 items")
    for record in records:
        if not isinstance(record, dict):
            raise ValueError("Payout history contains a non-object record")
        for key in ("blockHash", "transactionId", "payoutScriptHex"):
            if not isinstance(record.get(key), str):
                raise ValueError(f"Payout record is missing {key}")
    return json.dumps(records, separators=(",", ":"), ensure_ascii=False)


def file_digest(path: Path) -> str:
    digest = hashlib.sha256()
    with path.open("rb") as stream:
        for chunk in iter(lambda: stream.read(1024 * 1024), b""):
            digest.update(chunk)
    return digest.hexdigest()


def build_backup(
    output: Path,
    header_journal: Path | None,
    config_xml: Path | None,
    payout_xml: Path | None,
) -> None:
    settings_bytes = json.dumps(
        parse_android_preferences(config_xml), separators=(",", ":"), ensure_ascii=False
    ).encode("utf-8")
    payout_bytes = parse_payout_preferences(payout_xml).encode("utf-8")
    if len(settings_bytes) > MAX_JSON_BYTES or len(payout_bytes) > MAX_JSON_BYTES:
        raise ValueError("Converted settings or payout metadata exceeds the backup size limit")

    payloads: list[tuple[str, Path | bytes]] = [
        ("settings.json", settings_bytes),
        ("payout-watch.json", payout_bytes),
    ]
    if header_journal is not None:
        size = header_journal.stat().st_size
        if size <= 0 or size > MAX_HEADER_BYTES or size % HEADER_BYTES != 0:
            raise ValueError(
                "Header journal must be non-empty, 80-byte aligned and within the app limit"
            )
        payloads.insert(0, ("header-journal.bin", header_journal))

    entries = []
    for name, source in payloads:
        if isinstance(source, Path):
            length = source.stat().st_size
            digest = file_digest(source)
        else:
            length = len(source)
            digest = hashlib.sha256(source).hexdigest()
        entries.append({"name": name, "length": length, "sha256": digest})

    manifest = {
        "schema": 1,
        "packageName": PACKAGE_NAME,
        "appVersion": "v2.3-adb-extracted",
        "createdAtMillis": int(time.time() * 1000),
        "entries": entries,
    }
    output.parent.mkdir(parents=True, exist_ok=True)
    with zipfile.ZipFile(output, "w", compression=zipfile.ZIP_DEFLATED, compresslevel=1) as archive:
        archive.writestr("manifest.json", json.dumps(manifest, separators=(",", ":")))
        for name, source in payloads:
            if isinstance(source, Path):
                archive.write(source, arcname=name)
            else:
                archive.writestr(name, source)

    print(f"Created: {output}")
    print(f"Archive SHA-256: {file_digest(output)}")
    print(f"Entries: {', '.join(item['name'] for item in entries)}")
    print("NOTE: The Android app must still validate the header journal from Mainnet genesis.")


def main() -> int:
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--header-journal", type=Path, required=True, help="run-as exported files/bitcoin-mainnet-headers.dat")
    parser.add_argument("--config-xml", type=Path, required=True, help="run-as exported shared_prefs/cfg.xml")
    parser.add_argument("--payout-xml", type=Path, help="run-as exported shared_prefs/mined_payout_watch_v1.xml")
    parser.add_argument("--output", type=Path, required=True, help="Output .zip backup")
    args = parser.parse_args()
    if args.header_journal is None or args.config_xml is None:
        parser.error("--header-journal and --config-xml are required for a complete legacy migration")

    for path in (args.header_journal, args.config_xml, args.payout_xml):
        if path is not None and not path.is_file():
            parser.error(f"Input file does not exist: {path}")
    try:
        build_backup(args.output, args.header_journal, args.config_xml, args.payout_xml)
    except (OSError, ET.ParseError, ValueError, KeyError, json.JSONDecodeError, zipfile.BadZipFile) as exc:
        print(f"ERROR: {exc}", file=sys.stderr)
        return 1
    return 0


if __name__ == "__main__":
    raise SystemExit(main())
