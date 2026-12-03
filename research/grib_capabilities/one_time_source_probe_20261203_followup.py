"""One-time follow-up on provider availability and bounded transfer alternatives."""
import json
import re
import urllib.error
import urllib.request
from urllib.parse import unquote

class NoRedirect(urllib.request.HTTPRedirectHandler):
    def redirect_request(self, req, fp, code, msg, headers, newurl):
        return None

opener = urllib.request.build_opener(NoRedirect())

def emit(stage, **fields):
    print(json.dumps({"stage":stage,**fields},sort_keys=True),flush=True)

def request(stage,url,method="HEAD",headers=None,cap=0):
    try:
        h={"Accept-Encoding":"identity","User-Agent":"MeteoOne-source-capability-probe/1"}
        h.update(headers or {})
        with opener.open(urllib.request.Request(url,method=method,headers=h),timeout=25) as r:
            emit(stage,status=r.status,length=r.headers.get("Content-Length"),encoding=r.headers.get("Content-Encoding"),range_support=r.headers.get("Accept-Ranges"),content_range=r.headers.get("Content-Range"))
            if cap:
                data=r.read(cap+1)
                if len(data)>cap:
                    emit(stage,result="SIZE_LIMIT")
                    return None
                return data
    except urllib.error.HTTPError as e:
        emit(stage,status=e.code)
    except (OSError,ValueError) as e:
        emit(stage,result="IO_OR_PROTOCOL",exception_type=type(e).__name__)
    return None

base="https://opendata.dwd.de/weather/nwp/icon/grib/"
for cycle in ("06","12"):
    for field in ("t_2m","clat","clon"):
        data=request(f"DWD_{cycle}_{field}_LIST",base+cycle+"/"+field+"/",method="GET",cap=2*1024*1024)
        if data is None: continue
        names=sorted(set(unquote(x) for x in re.findall(r'href="([^"]+\.grib2\.bz2)"',data.decode("utf-8","replace"))))
        runs=sorted(set(re.findall(r"2026\d{6}", "\n".join(names))))
        emit(f"DWD_{cycle}_{field}_FILES", count=len(names),runs=runs,examples=names[:2])
        for name in names[:1]:
            if re.fullmatch(r"[a-zA-Z0-9_.-]+\.grib2\.bz2",name):
                request(f"DWD_{cycle}_{field}_EXAMPLE",base+cycle+"/"+field+"/"+name)
root="https://www.ncei.noaa.gov/oa/global-historical-climatology-network/hourly/access/by-year/2026/"
filename="GHCNh_USW00003812_2026"
request("GHCNH_PSV",root+"psv/"+filename+".psv")
request("GHCNH_PSV_GZIP",root+"psv/"+filename+".psv",headers={"Accept-Encoding":"gzip"})
request("GHCNH_GZIP_OBJECT",root+"psv/"+filename+".psv.gz")
request("GHCNH_PARQUET",root+"parquet/"+filename+".parquet")
request("GHCNH_RANGE",root+"psv/"+filename+".psv",method="GET",headers={"Range":"bytes=0-63"},cap=64)
