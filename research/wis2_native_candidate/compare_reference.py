from __future__ import annotations

import hashlib
import json
import math
import os
import subprocess
import sys
import tempfile
import zipfile
from datetime import datetime
from pathlib import Path

from eccodes import codes_bufr_new_from_file, codes_get, codes_is_missing, codes_release, codes_set

FIELDS = (
    "latitude", "longitude", "heightOfStationGroundAboveMeanSeaLevel",
    "airTemperature", "pressureReducedToMeanSeaLevel", "windSpeed", "windDirection",
)
DIGEST = "3340b18e07199dc3d3129350a045530f1958b0516aa2c439571c9785dc591bcf"


def main() -> None:
    corpus, executable, definitions = map(Path, sys.argv[1:])
    assert hashlib.sha256(corpus.read_bytes()).hexdigest() == DIGEST
    # Keep distro Python/ecCodes isolated from the pinned candidate's library path.
    env = dict(os.environ)
    env.pop("LD_LIBRARY_PATH", None)
    env.pop("ECCODES_DEFINITION_PATH", None)
    count = 0
    with zipfile.ZipFile(corpus) as z, tempfile.TemporaryDirectory() as temp:
        samples = json.loads(z.read("manifest.json"))["samples"]
        assert len(samples) == 36 and len({s["wigos"] for s in samples}) == 12
        assert set(z.namelist()) == {"manifest.json"} | {s["file"] for s in samples}
        path = Path(temp) / "sample.bufr4"
        for sample in samples:
            raw = z.read(sample["file"])
            assert 12 <= len(raw) <= 4096 and len(raw) == sample["bytes"]
            assert hashlib.sha256(raw).hexdigest() == sample["sha256"]
            path.write_bytes(raw)
            with path.open("rb") as f:
                h = codes_bufr_new_from_file(f)
                assert h is not None
                try:
                    codes_set(h, "unpack", 1)
                    expected = [math.nan if codes_is_missing(h, k) else float(codes_get(h, k)) for k in FIELDS]
                finally:
                    codes_release(h)
            proc = subprocess.run(
                [str(executable), str(definitions), str(path)],
                capture_output=True, text=True, timeout=15, check=True,
            )
            ident, stamp, *raw_values = proc.stdout.strip().split("\t")
            assert ident == sample["wigos"]
            assert datetime.fromisoformat(stamp) == datetime.fromisoformat(sample["named_time"])
            assert len(raw_values) == len(expected)
            for key, actual, target in zip(FIELDS, map(float, raw_values), expected):
                assert math.isnan(actual) if math.isnan(target) else math.isclose(actual, target, rel_tol=1e-10, abs_tol=1e-9), key
            count += 1
        for bad in (b"", raw[:-1], raw + b"x", raw[:7] + b"\x03" + raw[8:], raw[:-4] + b"0000", b"x" * 4097):
            path.write_bytes(bad)
            proc = subprocess.run([str(executable), str(definitions), str(path)], capture_output=True, timeout=15)
            assert proc.returncode == 1 and not proc.stdout
    print(f"PINNED_BUFR_EQUIVALENCE_PASS={count} fields={len(FIELDS)} malformed_rejections=6")


if __name__ == "__main__":
    main()
