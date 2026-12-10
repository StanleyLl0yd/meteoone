from __future__ import annotations

import argparse
import json
import urllib.request
from datetime import datetime, timezone
from pathlib import Path

from research.http_security import open_with_validated_redirects, read_bounded

from .prospective import digest, read_capture, require, truth_windows, utc

ROOT = "https://noaa-ghcnh-pds.s3.amazonaws.com/hourly"
YEAR = 2026


def reject_redirect(_):
    raise ValueError("Public pilot downloads do not follow redirects")


def fetch(url, limit):
    request = urllib.request.Request(url, headers={"Accept-Encoding": "identity",
                                                   "User-Agent": "MeteoOneResearch/0.1"})
    with open_with_validated_redirects(request, timeout_seconds=30,
                                       validate_redirect=reject_redirect) as response:
        require(response.status == 200 and response.geturl() == url, "Unexpected response")
        raw = read_bounded(response, max_bytes=limit, url=url)
        require(bool(raw), "Empty provider payload")
        metadata = {"url": url, "bytes": len(raw), "sha256": digest(raw),
                    "etag": response.headers.get("ETag"),
                    "last_modified": response.headers.get("Last-Modified")}
        return raw, metadata


def prepare(captures, directory, capture_sha):
    windows = truth_windows(captures)
    require(datetime.now(timezone.utc) >= max(w[3] for w in windows),
            "Future verification window has not ended")
    require(all(a.year == b.year == YEAR for _,_,a,b in windows),
            "This fixed December pilot only supports the 2026 archive")
    directory.mkdir(parents=True, exist_ok=False)
    files = [("ghcnh-station-list.txt", ROOT+"/doc/ghcnh-station-list.txt", 8*1024*1024)]
    for _, station, _, _ in windows:
        filename = f"GHCNh_{station}_{YEAR}.psv"
        files.append((filename, f"{ROOT}/access/by-year/{YEAR}/psv/{filename}", 32*1024*1024))
    sources = {}
    for filename,url,limit in files:
        raw, meta = fetch(url,limit)
        (directory/filename).write_bytes(raw)
        sources[filename] = meta
    plan = "".join(f"{grid}\t{station}\t{start.isoformat()}\t{end.isoformat()}\n"
                   for grid,station,start,end in windows)
    (directory/"windows.tsv").write_text(plan,encoding="utf-8")
    (directory/"source-manifest.json").write_text(json.dumps({
        "capture_sha256": capture_sha, "collected_at": datetime.now(timezone.utc).isoformat(),
        "files": sources, "windows_sha256": digest(plan.encode("utf-8")),
    },indent=2,sort_keys=True)+"\n",encoding="utf-8")


def main():
    parser = argparse.ArgumentParser(description="Fetch immutable public GHCNh pilot inputs")
    parser.add_argument("--capture",type=Path,required=True)
    parser.add_argument("--manifest",type=Path,required=True)
    parser.add_argument("--capture-sha256",required=True)
    parser.add_argument("--probe-sha",required=True)
    parser.add_argument("--artifact-created-at",required=True)
    parser.add_argument("--out-dir",type=Path,required=True)
    args = parser.parse_args()
    captures = read_capture(args.capture,args.manifest,args.capture_sha256,args.probe_sha,
                            utc(args.artifact_created_at))
    prepare(captures,args.out_dir,args.capture_sha256)


if __name__ == "__main__":
    main()
