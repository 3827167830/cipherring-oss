import json, re, urllib.request, urllib.parse
from . import register

UA = {"User-Agent": "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 "
                    "(KHTML, like Gecko) Chrome/120.0 Safari/537.36",
      "Accept-Language": "zh-CN,zh;q=0.9"}

def _get(url, timeout=15):
    rq = urllib.request.Request(url, headers=UA)
    return urllib.request.urlopen(rq, timeout=timeout).read().decode("utf-8", "ignore")

def _bing(q, site=None):
    if site: q = f"site:{site} {q}"
    url = "https://cn.bing.com/search?q=" + urllib.parse.quote(q) + "&count=30"
    html = _get(url)
    items = []
    for m in re.finditer(r'<h2><a[^>]*?href="(https?://[^"]+)"[^>]*>(.*?)</a></h2>', html, re.S):
        href, title = m.group(1), re.sub(r"<[^>]+>", "", m.group(2))
        items.append({"url": href, "title": title.strip()[:120]})
    return items

def _pan(req):
    q = (req.args.get("q") or (req.get_json(silent=True) or {}).get("q") or "").strip()
    if not q: return {"ok": False, "err": "need q"}, 400
    res = {}
    for name, site in [("baidu", "pan.baidu.com"), ("aliyun", "aliyundrive.com"),
                       ("quark", "pan.quark.cn"), ("115", "115.com"),
                       ("xunlei", "pan.xunlei.com"), ("123pan", "123pan.com")]:
        try:
            res[name] = _bing(q, site)[:6]
        except Exception as e:
            res[name] = [{"err": str(e)}]
    total = sum(len(v) for v in res.values() if isinstance(v, list))
    return {"ok": True, "q": q, "total": total, "sources": res}

def _torrent(req):
    q = (req.args.get("q") or (req.get_json(silent=True) or {}).get("q") or "").strip()
    if not q: return {"ok": False, "err": "need q"}, 400
    out = []
    for site in ["sukebei.nyaa.si", "nyaa.si", "btdig.com", "thepiratebay.org"]:
        try:
            for it in _bing(q, site)[:8]:
                out.append(it)
        except Exception:
            pass
    return {"ok": True, "q": q, "count": len(out), "items": out[:40]}

def _web(req):
    q = (req.args.get("q") or (req.get_json(silent=True) or {}).get("q") or "").strip()
    if not q: return {"ok": False, "err": "need q"}, 400
    try:
        items = _bing(q)[:20]
    except Exception as e:
        return {"ok": False, "err": str(e)}, 500
    return {"ok": True, "q": q, "count": len(items), "items": items}

register("search", "资源搜索", "网盘/磁力/网页聚合搜索",
         {"search_pan": _pan, "search_torrent": _torrent, "search_web": _web})
