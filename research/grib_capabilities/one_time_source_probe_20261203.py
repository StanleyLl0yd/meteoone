"""One-time public source structural probe; no device data or raw payloads retained."""
import bz2
from collections import Counter
import json
import re
import time
import urllib.error
import urllib.parse
import urllib.request
from research.grib_capabilities.grib2 import inspect_grib2

MIB = 1024 * 1024

class NoRedirect(urllib.request.HTTPRedirectHandler):
    def redirect_request(self, req, fp, code, msg, headers, newurl):
        return None

opener = urllib.request.build_opener(NoRedirect())

def emit(stage, **fields):
    print(json.dumps({"stage": stage, **fields}, sort_keys=True), flush=True)

def fetch(stage, url, limit, expected=200, byte_range=None):
    headers = {"Accept-Encoding": "identity", "User-Agent": "MeteoOne-source-capability-probe/1"}
    if byte_range:
        headers["Range"] = f"bytes={byte_range[0]}-{byte_range[1]}"
    try:
        with opener.open(urllib.request.Request(url, headers=headers), timeout=25) as r:
            declared = r.headers.get("Content-Length")
            status = r.status
            if status != expected:
                emit(stage, status=status, result="UNEXPECTED_STATUS")
                return None
            if declared is not None and int(declared) > limit:
                emit(stage, status=status, bytes=int(declared), result="SIZE_LIMIT")
                return None
            if byte_range and not re.fullmatch(
                f"bytes {byte_range[0]}-{byte_range[1]}/[0-9]+", r.headers.get("Content-Range", "")
            ):
                emit(stage, status=status, result="CONTENT_RANGE_MISMATCH")
                return None
            payload = r.read(limit + 1)
            if len(payload) > limit:
                emit(stage, status=status, result="SIZE_LIMIT")
                return None
            if byte_range and len(payload) != byte_range[1] - byte_range[0] + 1:
                emit(stage, status=status, result="RANGE_LENGTH_MISMATCH")
                return None
            emit(stage, status=status, bytes=len(payload), result="OK")
            return payload
    except urllib.error.HTTPError as e:
        emit(stage, status=e.code, result="HTTP_ERROR")
    except (OSError, ValueError, urllib.error.URLError) as e:
        emit(stage, result="IO_OR_PROTOCOL", exception_type=type(e).__name__)
    return None

def grib(stage, data, compressed=False):
    if data is None:
        return
    try:
        if compressed:
            d = bz2.BZ2Decompressor()
            data = d.decompress(data, max_length=64*MIB+1)
            if len(data) > 64*MIB or not d.eof or d.unused_data:
                raise ValueError("invalid bounded bzip2 stream")
        messages = inspect_grib2(data)
        descriptors = Counter()
        precip = []
        for m in messages:
            descriptors[(m.discipline, m.parameter_category, m.parameter_number, m.product_definition_template)] += 1
            cursor = m.offset + 16
            while cursor < m.offset+m.length-4:
                n = int.from_bytes(data[cursor:cursor+4], "big")
                section = data[cursor:cursor+n]
                if section[4] == 4:
                    if m.discipline == 0 and m.parameter_category == 1 and m.parameter_number == 8 and m.product_definition_template == 8 and len(section) >= 58:
                        precip.append({"surface": section[22], "start_unit": section[17], "start": int.from_bytes(section[18:22], "big"), "stat_process": section[46], "range_unit": section[48], "range_length": int.from_bytes(section[49:53], "big")})
                    break
                cursor += n
        emit(stage, result="STRUCTURAL_OK", message_count=len(messages), descriptor_counts=[{"descriptor": list(k), "count":v} for k,v in sorted(descriptors.items())], precipitation_intervals=precip)
    except (ValueError, OSError, TypeError) as e:
        emit(stage, result="STRUCTURAL_ERROR", exception_type=type(e).__name__)

for lead in (11, 12):
    q = {"file":f"gfs.t06z.pgrb2.0p25.f{lead:03d}", "dir":"/gfs.20261203/06/atmos",
         "subregion":"", "leftlon":"2.25","rightlon":"2.25","toplat":"48.75","bottomlat":"48.75"}
    for var in "APCP DPT GUST PRMSL RH TCDC TMP UGRD VGRD VIS".split():
        q["var_"+var]="on"
    for level in ("2_m_above_ground","10_m_above_ground","entire_atmosphere","mean_sea_level","surface"):
        q["lev_"+level]="on"
    p=fetch(f"NOAA_F{lead:03d}", "https://nomads.ncep.noaa.gov/cgi-bin/filter_gfs_0p25.pl?"+urllib.parse.urlencode(q), 2*MIB)
    grib(f"NOAA_F{lead:03d}_GRIB",p)
    if lead==11:
        time.sleep(10)

prefix="https://data.ecmwf.int/forecasts/20261203/06z/ifs/0p25/oper/20261203060000-12h-oper-fc"
idx=fetch("ECMWF_INDEX",prefix+".index",2*MIB)
if idx is not None:
    try:
        rows=[json.loads(line) for line in idx.decode("utf-8").splitlines() if line.strip()]
        selected=[r for r in rows if r.get("param")=="2t" and r.get("levtype")=="sfc"]
        emit("ECMWF_INDEX_STRUCTURE", rows=len(rows), temperature_matches=len(selected), stream_counts=dict(Counter(str(r.get("stream")) for r in rows)), step_counts=dict(Counter(str(r.get("step")) for r in rows)))
        if len(selected)==1:
            offset,length=selected[0]["_offset"],selected[0]["_length"]
            if isinstance(offset,int) and isinstance(length,int) and offset>=0 and 0<length<=16*MIB:
                grib("ECMWF_GRIB", fetch("ECMWF_RANGE",prefix+".grib2",length,206,(offset,offset+length-1)))
    except (ValueError, KeyError, TypeError) as e:
        emit("ECMWF_INDEX_STRUCTURE", result="PARSE_ERROR",exception_type=type(e).__name__)

dwd="https://opendata.dwd.de/weather/nwp/icon/grib/06/"
for field, filename, cap in [
    ("t_2m","icon_global_icosahedral_single-level_2026120306_011_T_2M.grib2.bz2",8*MIB),
    ("clat","icon_global_icosahedral_time-invariant_2026120306_CLAT.grib2.bz2",4*MIB),
    ("clon","icon_global_icosahedral_time-invariant_2026120306_CLON.grib2.bz2",4*MIB)]:
    grib("DWD_"+field.upper()+"_GRIB", fetch("DWD_"+field.upper(),dwd+field+"/"+filename,cap), compressed=True)

ghcnh="https://www.ncei.noaa.gov/oa/global-historical-climatology-network/hourly/"
catalog=fetch("GHCNH_CATALOG",ghcnh+"doc/ghcnh-station-list.txt",8*MIB)
if catalog is not None:
    try:
        lines=catalog.decode("utf-8").splitlines()
        emit("GHCNH_CATALOG_STRUCTURE",lines=len(lines),min_line_length=min(map(len,lines),default=0),max_line_length=max(map(len,lines),default=0))
    except UnicodeError:
        emit("GHCNH_CATALOG_STRUCTURE",result="DECODE_ERROR")
# Public documentation/example station; not derived from device data.
station=fetch("GHCNH_PUBLIC_EXAMPLE_2026",ghcnh+"access/by-year/2026/psv/GHCNh_USW00003812_2026.psv",32*MIB)
if station is not None:
    try:
        lines=station.decode("utf-8").splitlines()
        emit("GHCNH_PUBLIC_EXAMPLE_STRUCTURE",rows=max(0,len(lines)-1),header_columns=len(lines[0].split("|")) if lines else 0)
    except UnicodeError:
        emit("GHCNH_PUBLIC_EXAMPLE_STRUCTURE",result="DECODE_ERROR")
