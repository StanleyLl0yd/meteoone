import hashlib, json, pathlib, re, subprocess

prefix = "https://data.ecmwf.int/forecasts/20261203/06z/ifs/0p25/oper/20261203060000-12h-oper-fc"
out = pathlib.Path("forecast/data/src/androidTest/assets/ecmwf_probe")
out.mkdir(parents=True, exist_ok=True)

def get(url, path, limit, headers=()):
    args = ["curl", "--silent", "--show-error", "--fail", "--proto", "=https",
            "--connect-timeout", "20", "--max-time", "120",
            "--max-filesize", str(limit), "--dump-header", str(path)+".headers",
            "--output", str(path), "--write-out", "%{http_code}",
            "--header", "Accept-Encoding: identity"]
    for h in headers:
        args += ["--header", h]
    status = subprocess.check_output(args + [url], text=True)
    data = path.read_bytes()
    assert 0 < len(data) <= limit
    raw = pathlib.Path(str(path)+".headers")
    response_headers = raw.read_text()
    raw.unlink()
    return status, data, response_headers

status, idx, _ = get(prefix+".index", out/"index", 2*1024*1024)
assert status == "200"
entries = [json.loads(line) for line in idx.splitlines() if line.strip()]
matches = [e for e in entries if e.get("param") == "2t" and e.get("levtype") == "sfc"]
assert len(matches) == 1, len(matches)
entry = matches[0]
offset, length = int(entry["_offset"]), int(entry["_length"])
assert offset >= 0 and 0 < length <= 16*1024*1024
end = offset + length - 1
byte_range = f"bytes={offset}-{end}"
status, field, headers = get(prefix+".grib2", out/"field", length, ["Range: "+byte_range])
assert status == "206" and len(field) == length and field[:4] == b"GRIB" and field[-4:] == b"7777"
ranges = re.findall(r"^Content-Range:\s*(bytes [^\r\n]+)", headers, re.I|re.M)
assert len(ranges) == 1 and re.fullmatch(rf"bytes {offset}-{end}/(?:[0-9]+|\*)", ranges[0]), ranges
assert hashlib.sha256(idx).hexdigest() == "73d030bc347db7b64ec4f948c976fcc26d319f8b146a176cc1990ad28b12091e"
assert hashlib.sha256(field).hexdigest() == "3ff24f1673b5acf42760ca0e50eb039726979d096630acb3ee5c8fe9cdb555e7"
(out/"content-range").write_text(ranges[0])
(out/"range").write_text(byte_range)
print("ECMWF_CAPTURE", "index_sha256="+hashlib.sha256(idx).hexdigest(),
      "field_sha256="+hashlib.sha256(field).hexdigest(), "range="+byte_range, "bytes="+str(length))
