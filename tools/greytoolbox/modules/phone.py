import json, urllib.request
from . import register

def _lookup(req):
    tel = (req.get_json(silent=True) or {}).get("tel") or req.args.get("tel", "")
    tel = tel.strip()
    if len(tel) != 11 or not tel.isdigit():
        return {"ok": False, "err": "need 11-digit tel"}, 400
    out = {"ok": True, "tel": tel, "tel_masked": tel[:3] + "****" + tel[7:]}
    try:
        u = f"https://cx.shouji.360.cn/phonearea.php?number={tel}"
        rq = urllib.request.Request(u, headers={"User-Agent": "Mozilla/5.0"})
        d = json.loads(urllib.request.urlopen(rq, timeout=10).read().decode())
        out.update(d.get("data") or {})
        out["source"] = "360"
    except Exception as e:
        out["err"] = str(e); out["ok"] = False
    return out

register("phone", "号码归属", "手机号 → 省份/城市/运营商",
         {"phone": _lookup})
