"""Temporary public-source probe, no device data or retained payloads."""
import json
import re
import subprocess
import sys
import tempfile
import time
import urllib.error
import urllib.request
from pathlib import Path
from urllib.parse import unquote

MIB = 1024 * 1024

class NoRedirect(urllib.request.HTTPRedirectHandler):
    def redirect_request(self, req, fp, code, msg, headers, newurl):
        return None

opener = urllib.request.build_opener(NoRedirect())

def emit(stage, **fields):
    print(json.dumps({"stage": stage, **fields}, sort_keys=True), flush=True)

def get(stage, url, cap, headers=None, method="GET"):
    h = {"Accept-Encoding": "identity", "User-Agent": "MeteoOne-source-capability-probe/1"}
    h.update(headers or {})
    try:
        with opener.open(urllib.request.Request(url, headers=h, method=method), timeout=25) as r:
            data = r.read(cap + 1) if method != "HEAD" else b""
            if len(data) > cap:
                emit(stage, status=r.status, result="SIZE_LIMIT")
                return None
            emit(stage, status=r.status, bytes=len(data), content_range=r.headers.get("Content-Range"),
                 content_length=r.headers.get("Content-Length"), encoding=r.headers.get("Content-Encoding"),
                 strong_etag=bool(re.fullmatch(r'"[!#-~]*"', r.headers.get("ETag", ""))))
            return r.status, r.headers, data
    except urllib.error.HTTPError as error:
        emit(stage, status=error.code)
    except (OSError, ValueError) as error:
        emit(stage, result="IO_OR_PROTOCOL", exception_type=type(error).__name__)
    return None

def ghcnh():
    url = "https://www.ncei.noaa.gov/oa/global-historical-climatology-network/hourly/access/by-year/2026/psv/GHCNh_USW00003812_2026.psv"
    size = 4 * MIB
    started = time.monotonic()
    offset = 0
    total = None
    etag = None
    carry = b""
    rows = 0
    max_line = 0
    columns = None
    attributes = None
    while total is None or offset < total:
        end = min(offset + size - 1, (total or 64 * MIB) - 1)
        headers = {"Range": f"bytes={offset}-{end}"}
        if etag is not None:
            headers["If-Match"] = etag
        result = get("GHCNH_RANGE", url, end - offset + 1, headers)
        if result is None:
            return
        status, response_headers, data = result
        match = re.fullmatch(r"bytes (\d+)-(\d+)/(\d+)", response_headers.get("Content-Range", ""))
        tag = response_headers.get("ETag", "")
        if (status != 206 or not match or not re.fullmatch(r'"[!#-~]*"', tag)
                or (etag is not None and tag != etag)
                or response_headers.get("Content-Encoding", "identity").lower() != "identity"):
            emit("GHCNH_VALIDATION", result="UNSTABLE_OR_UNSUPPORTED")
            return
        a, b, length = map(int, match.groups())
        if (a != offset or b != min(end, length - 1) or len(data) != b - a + 1
                or not 0 < length <= 64 * MIB or (total is not None and length != total)):
            emit("GHCNH_VALIDATION", result="INVALID_RANGE")
            return
        total, etag, offset = length, tag, b + 1
        lines = (carry + data).split(b"\n")
        carry = lines.pop()
        if len(carry) > 65536:
            emit("GHCNH_VALIDATION", result="LINE_LIMIT")
            return
        for line in lines:
            decoded = line.decode("utf-8", "strict").rstrip("\r")
            max_line = max(max_line, len(line))
            if not decoded.strip():
                continue
            if columns is None:
                names = [name.strip().lstrip("\ufeff").lower() for name in decoded.split("|")]
                columns = len(names)
                attributes = all(f"temperature_{suffix}" in names for suffix in (
                    "measurement_code", "quality_code", "report_type", "source_code", "source_station_id"))
                emit("GHCNH_HEADER", columns=columns, temperature_attributes=attributes,
                     station=any(x in names for x in ("station_id", "station")),
                     date=any(x in names for x in ("date", "datetime")),
                     coordinates=all(x in names for x in ("latitude", "longitude", "elevation")))
            else:
                if len(decoded.split("|")) != columns:
                    emit("GHCNH_VALIDATION", result="COLUMN_MISMATCH")
                    return
                rows += 1
        if time.monotonic() - started > 45:
            emit("GHCNH_VALIDATION", result="ELAPSED_GUARD")
            return
    if carry:
        decoded = carry.decode("utf-8", "strict").rstrip("\r")
        if decoded.strip():
            if len(decoded.split("|")) != columns:
                emit("GHCNH_VALIDATION", result="COLUMN_MISMATCH")
                return
            rows += 1
        max_line = max(max_line, len(carry))
    emit("GHCNH_VALIDATION", result="COMPLETE", bytes=total, rows=rows,
         max_line_bytes=max_line, elapsed_seconds=round(time.monotonic() - started, 2))
    get("GHCNH_NEGATIVE_IF_MATCH", url, 64, {"Range": "bytes=0-63", "If-Match": '"meteoone-deliberately-invalid-validator"'})

def dwd():
    base = "https://opendata.dwd.de/weather/nwp/icon/grib/"
    for cycle in ("00", "06", "12", "18"):
        for field in ("t_2m", "clat", "clon"):
            folder = f"{base}{cycle}/{field}/"
            response = get(f"DWD_{cycle}_{field}_LIST", folder, 2 * MIB)
            if response is None:
                continue
            _, _, data = response
            names = sorted(set(unquote(x) for x in re.findall(
                r'href="([^"]+\.grib2\.bz2)"', data.decode("utf-8", "strict"))))
            names = [n for n in names if re.fullmatch(r"[a-zA-Z0-9_.-]+\.grib2\.bz2", n)]
            emit(f"DWD_{cycle}_{field}_FILES", count=len(names), examples=names[:1])
            if names:
                get(f"DWD_{cycle}_{field}_SAMPLE", folder + names[0], 8 * MIB if field == "t_2m" else 4 * MIB)

def ecmwf():
    prefix = "https://data.ecmwf.int/forecasts/20261203/06z/ifs/0p25/oper/20261203060000-12h-oper-fc"
    index = get("ECMWF_INDEX", prefix + ".index", 2 * MIB)
    if index is None:
        return
    rows = [json.loads(line) for line in index[2].decode("utf-8").splitlines() if line.strip()]
    selected = [r for r in rows if r.get("param") == "2t" and r.get("levtype") == "sfc"]
    if len(selected) != 1:
        emit("ECMWF_SELECTION", matches=len(selected))
        return
    offset, length = selected[0]["_offset"], selected[0]["_length"]
    if not isinstance(offset, int) or not isinstance(length, int) or offset < 0 or not 0 < length <= 16 * MIB:
        emit("ECMWF_SELECTION", result="INVALID_RANGE")
        return
    response = get("ECMWF_RANGE", prefix + ".grib2", length,
                   {"Range": f"bytes={offset}-{offset + length - 1}"})
    if response is None or response[0] != 206 or len(response[2]) != length:
        return
    if not re.fullmatch(f"bytes {offset}-{offset + length - 1}/[0-9]+", response[1].get("Content-Range", "")):
        emit("ECMWF_RANGE", result="INVALID_CONTENT_RANGE")
        return
    keys = ("edition,discipline,parameterCategory,parameterNumber,productDefinitionTemplateNumber,"
            "gridDefinitionTemplateNumber,dataRepresentationTemplateNumber,typeOfFirstFixedSurface:l,"
            "scaleFactorOfFirstFixedSurface,scaledValueOfFirstFixedSurface,dataDate,dataTime,"
            "indicatorOfUnitOfTimeRange,forecastTime,Ni,Nj,numberOfValues,"
            "iScansNegatively,jScansPositively,jPointsAreConsecutive,alternativeRowScanning,"
            "latitudeOfFirstGridPointInDegrees,longitudeOfFirstGridPointInDegrees,"
            "iDirectionIncrementInDegrees,jDirectionIncrementInDegrees,min,max")
    with tempfile.TemporaryDirectory() as directory:
        path = Path(directory) / "temperature.grib2"
        path.write_bytes(response[2])
        result = subprocess.run(["grib_get", "-p", keys, str(path)], text=True,
                                capture_output=True, timeout=30, check=False)
        emit("ECMWF_DECODE", exit_code=result.returncode, keys=keys, values=result.stdout.strip()[:2048],
             error_type="ECCODES_ERROR" if result.returncode else None)

if "--ecmwf" in sys.argv:
    ecmwf()
else:
    ghcnh()
    dwd()
