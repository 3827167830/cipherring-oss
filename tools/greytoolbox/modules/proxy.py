import os, re, json, time, threading, random, urllib.request, concurrent.futures
from . import register

STORE = "/root/workspace/greytoolbox/data/proxies.json"
POOL = {"list": [], "updated": 0, "valid": []}
_lock = threading.Lock()

SOURCES = [
    ("TheSpeedX", "https://raw.githubusercontent.com/TheSpeedX/PROXY-List/master/http.txt"),
    ("TheSpeedX-s5", "https://raw.githubusercontent.com/TheSpeedX/PROXY-List/master/socks5.txt"),
    ("monosans", "https://raw.githubusercontent.com/monosans/proxy-list/main/proxies/http.txt"),
    ("clarketm", "https://raw.githubusercontent.com/clarketm/proxy-list/master/proxy-list-raw.txt"),
    ("proxy-list.download", "https://www.proxy-list.download/api/v1/get?type=http"),
]

MIRRORS = ["https://gh-proxy.com/", "https://ghfast.top/", "https://ghproxy.net/"]

def _fetch(url, timeout=20):
    rq = urllib.request.Request(url, headers={"User-Agent": "Mozilla/5.0"})
    try:
        return urllib.request.urlopen(rq, timeout=timeout).read().decode("utf-8", "ignore")
    except Exception:
        if "raw.githubusercontent.com" in url:
            for m in MIRRORS:
                try:
                    rq2 = urllib.request.Request(m + url, headers={"User-Agent": "Mozilla/5.0"})
                    return urllib.request.urlopen(rq2, timeout=timeout).read().decode("utf-8", "ignore")
                except Exception:
                    continue
        raise

def _harvest(req):
    found, log = [], []
    for name, url in SOURCES:
        try:
            txt = _fetch(url)
            got = re.findall(r"(\d{1,3}(?:\.\d{1,3}){3}:\d{2,5})", txt)
            log.append(f"{name}: {len(got)}")
            found.extend(got)
        except Exception as e:
            log.append(f"{name}: ERR {type(e).__name__}")
    uniq = list(dict.fromkeys(found))
    with _lock:
        POOL["list"] = uniq
        POOL["updated"] = time.time()
    return {"ok": True, "raw": len(found), "unique": len(uniq), "sources": log}

def _check_one(p, timeout=6):
    try:
        op = urllib.request.build_opener(urllib.request.ProxyHandler({"http": f"http://{p}", "https": f"http://{p}"}))
        t = time.time()
        r = op.open("http://httpbin.org/ip", timeout=timeout).read()
        return (p, round(time.time()-t, 2), len(r))
    except Exception:
        return None

def _check(req):
    n = int(req.args.get("n", 60))
    pool = POOL["list"]
    if not pool: return {"ok": False, "err": "pool empty, call harvest first"}, 400
    sample = random.sample(pool, min(n, len(pool)))
    good = []
    with concurrent.futures.ThreadPoolExecutor(max_workers=40) as ex:
        for r in ex.map(lambda p: _check_one(p), sample):
            if r: good.append({"proxy": r[0], "ms": int(r[1]*1000)})
    good.sort(key=lambda x: x["ms"])
    with _lock:
        POOL["valid"] = good
        json.dump(good, open(STORE, "w"), indent=1)
    return {"ok": True, "tested": len(sample), "valid": len(good), "sample": good[:10]}

def _get(req):
    if not POOL["valid"]:
        try: POOL["valid"] = json.load(open(STORE))
        except Exception: pass
    if not POOL["valid"]: return {"ok": False, "err": "no valid proxy"}, 400
    p = random.choice(POOL["valid"])
    return {"ok": True, "proxy": p["proxy"], "ms": p["ms"],
            "http": f"http://{p['proxy']}", "pool_size": len(POOL["valid"])}

def _stat(req):
    return {"ok": True, "raw_pool": len(POOL["list"]), "valid": len(POOL["valid"]),
            "updated": POOL["updated"], "store": STORE}

register("proxy", "代理池", "GitHub 免费源采集 + 并发验证 + 轮换",
         {"px_harvest": _harvest, "px_check": _check, "px_get": _get, "px_stat": _stat})
