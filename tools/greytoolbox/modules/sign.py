import json, os, re, time, urllib.request, urllib.parse
from . import register

UA = {"User-Agent": "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 "
                    "(KHTML, like Gecko) Chrome/120.0 Safari/537.36",
      "Referer": "https://www.bilibili.com/"}
CFG = "/root/workspace/greytoolbox/data/accounts.json"

def _load():
    if not os.path.exists(CFG): return {}
    try: return json.load(open(CFG))
    except Exception: return {}

def _post(url, data=None, cookie="", headers=None):
    h = dict(UA); h["Cookie"] = cookie
    if headers: h.update(headers)
    body = urllib.parse.urlencode(data).encode() if data else None
    rq = urllib.request.Request(url, data=body, headers=h)
    return json.loads(urllib.request.urlopen(rq, timeout=20).read().decode("utf-8", "ignore"))

def _bili(req):
    """B站签到（需 SESSDATA）"""
    cookie = (req.get_json(silent=True) or {}).get("cookie") or req.args.get("cookie", "")
    if "SESSDATA" not in cookie:
        acc = _load().get("bilibili")
        if not acc: return {"ok": False, "err": "need cookie with SESSDATA"}, 400
        cookie = acc
    out = {}
    try:
        csrf = re.search(r"bili_jct=([^;]+)", cookie)
        csrf = csrf.group(1) if csrf else ""
        r = _post("https://api.bilibili.com/x/web-interface/nav", cookie=cookie)
        out["login"] = r.get("data", {}).get("isLogin")
        out["uname"] = r.get("data", {}).get("uname")
        r2 = _post("https://api.bilibili.com/x/web-interface/coin/add",
                   {"bvid": "", "csrf": csrf}, cookie)
        out["sign"] = r2
    except Exception as e:
        out["err"] = str(e)
    return {"ok": True, **out}

def _tieba(req):
    cookie = (req.get_json(silent=True) or {}).get("cookie") or req.args.get("cookie", "")
    if "BDUSS" not in cookie:
        acc = _load().get("tieba")
        if not acc: return {"ok": False, "err": "need BDUSS"}, 400
        cookie = acc
    try:
        r = _post("https://tieba.baidu.com/mo/q/newmoindex", {"ie": "utf-8"},
                  cookie, {"Referer": "https://tieba.baidu.com/"})
        return {"ok": True, "resp": r}
    except Exception as e:
        return {"ok": False, "err": str(e)}, 500

def _netmusic(req):
    cookie = (req.get_json(silent=True) or {}).get("cookie") or req.args.get("cookie", "")
    if "MUSIC_U" not in cookie:
        acc = _load().get("netease")
        if not acc: return {"ok": False, "err": "need MUSIC_U"}, 400
        cookie = acc
    try:
        r = _post("https://music.163.com/api/point/dailyTask", {"type": "0"},
                  cookie, {"Referer": "https://music.163.com/"})
        return {"ok": True, "code": r.get("code"), "msg": r.get("message")}
    except Exception as e:
        return {"ok": False, "err": str(e)}, 500

def _save(req):
    d = req.get_json(silent=True) or {}
    name = d.get("name", "")
    cookie = d.get("cookie", "")
    if not name or not cookie: return {"ok": False, "err": "need name+cookie"}, 400
    cfg = _load(); cfg[name] = cookie
    os.makedirs(os.path.dirname(CFG), exist_ok=True)
    json.dump(cfg, open(CFG, "w"), ensure_ascii=False, indent=1)
    return {"ok": True, "saved": name, "accounts": list(cfg.keys())}

def _list(req):
    return {"ok": True, "accounts": list(_load().keys()), "path": CFG}

register("sign", "自动签到", "B站/贴吧/网易云 签到",
         {"sign_bili": _bili, "sign_tieba": _tieba, "sign_netmusic": _netmusic,
          "sign_save": _save, "sign_list": _list})
