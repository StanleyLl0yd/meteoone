from __future__ import annotations

import hashlib
import json
import tempfile
import unittest
from pathlib import Path
from unittest.mock import patch

from research.grib_capabilities.grib2 import inspect_grib2
from research.grib_capabilities.probe import DWD_FIELDS, ECMWF_FIELDS, NOAA_FIELDS
from research.grib_capabilities.tests.test_grib2 import grib2_message

from research.grib_decoder_candidates.corpus import (
    EXPECTED_PROVIDERS,
    MANIFEST_PREFIX,
    REPRESENTATIVE_SAMPLES,
    verify_corpus,
)


def _sha256(payload: bytes) -> str:
    return hashlib.sha256(payload).hexdigest()

def _raw_fixture(root: Path, *, bad_metadata: bool = False) -> dict:
    files: dict[str, bytes] = {"samples/ecmwf/index.jsonl": b"index\n"}
    samples = []
    for provider, directory, fields, grid, data in (
        ("NOAA_NOMADS", "noaa", NOAA_FIELDS, 0, 0),
        ("ECMWF_OPEN_DATA", "ecmwf", ECMWF_FIELDS, 0, 42),
        ("DWD_OPEN_DATA", "dwd", DWD_FIELDS, 101, 42),
    ):
        for field in fields:
            raw = grib2_message(
                grid_template=grid,
                product_template=8 if field == "total_precipitation" else 0,
                data_template=data,
            )
            relative = f"samples/{directory}/{field}.grib2"
            files[relative] = raw
            samples.append({
                "provider": provider, "field": field,
                "raw_size": len(raw), "raw_sha256": _sha256(raw),
                "compressed_size": None, "compressed_sha256": None,
                "messages": [message.to_dict() for message in inspect_grib2(raw)],
            })
    if bad_metadata:
        samples[0]["raw_size"] += 1
    pins = {
        "model_run": "2026-12-13T06:00:00Z", "forecast_hour": 6,
        "ecmwf_index_sha256": _sha256(files["samples/ecmwf/index.jsonl"]),
        "dwd_transport": "raw_grib2",
    }
    files["evidence.json"] = json.dumps({
        "schema_version": 3, "success": True, "errors": [],
        "model_run": pins["model_run"], "forecast_hour": pins["forecast_hour"],
        "sample_count": len(samples), "samples": samples,
        "providers": EXPECTED_PROVIDERS,
    }).encode()
    for relative, payload in files.items():
        path = root / relative
        path.parent.mkdir(parents=True, exist_ok=True)
        path.write_bytes(payload)
    (root / "SHA256SUMS").write_text(
        "".join(f"{_sha256(payload)}  {MANIFEST_PREFIX}{relative}\n"
                for relative, payload in sorted(files.items())), encoding="utf-8"
    )
    return {"corpus": pins}


class CorpusVerificationTest(unittest.TestCase):
    def test_accepts_complete_raw_provider_corpus(self) -> None:
        with tempfile.TemporaryDirectory() as directory:
            root = Path(directory)
            pins = _raw_fixture(root)
            with patch("research.grib_decoder_candidates.corpus._load_pins", return_value=pins):
                result = verify_corpus(root)
            self.assertEqual(result.file_count, 30)
            self.assertEqual(result.sample_count, 28)

    def test_rejects_raw_metadata_mismatch_even_with_valid_manifest(self) -> None:
        with tempfile.TemporaryDirectory() as directory:
            root = Path(directory)
            pins = _raw_fixture(root, bad_metadata=True)
            with patch("research.grib_decoder_candidates.corpus._load_pins", return_value=pins):
                with self.assertRaisesRegex(ValueError, "Raw corpus sample metadata mismatch"):
                    verify_corpus(root)

    def test_rejects_unsafe_manifest_path(self) -> None:
        with tempfile.TemporaryDirectory() as directory:
            root = Path(directory)
            (root / "SHA256SUMS").write_text(
                f"{'0' * 64}  {MANIFEST_PREFIX}../escape.grib2\n",
                encoding="utf-8",
            )

            with self.assertRaisesRegex(ValueError, "Unsafe artifact path"):
                verify_corpus(root)

    def test_rejects_provider_template_envelope_drift(self) -> None:
        with tempfile.TemporaryDirectory() as directory:
            root = Path(directory)
            files: dict[str, bytes] = {
                relative: b"representative"
                for relative in REPRESENTATIVE_SAMPLES.values()
            }
            files["samples/ecmwf/index.jsonl"] = b"index\n"

            providers = json.loads(json.dumps(EXPECTED_PROVIDERS))
            providers["DWD_OPEN_DATA"]["grid_definition_templates"] = [0]
            evidence = {
                "schema_version": 3,
                "success": True,
                "errors": [],
                "model_run": "2026-12-13T06:00:00Z",
                "forecast_hour": 6,
                "sample_count": 28,
                "samples": [{} for _ in range(28)],
                "providers": providers,
            }
            files["evidence.json"] = json.dumps(evidence).encode("utf-8")

            manifest_lines: list[str] = []
            for relative, payload in sorted(files.items()):
                path = root / relative
                path.parent.mkdir(parents=True, exist_ok=True)
                path.write_bytes(payload)
                manifest_lines.append(
                    f"{_sha256(payload)}  {MANIFEST_PREFIX}{relative}"
                )
            (root / "SHA256SUMS").write_text(
                "\n".join(manifest_lines) + "\n",
                encoding="utf-8",
            )

            with self.assertRaisesRegex(
                ValueError, "Measured decoder template envelope drifted"
            ):
                verify_corpus(root)


if __name__ == "__main__":
    unittest.main()
