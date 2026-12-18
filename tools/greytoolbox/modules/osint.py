import subprocess, shutil, json, re
from . import register

PY = "/opt/python/bin"

def _run(cmd, timeout=90):
    try:
        r = subprocess.run(cmd, capture_output=True, timeout=timeout,
                           env={"PATH": f"{PY}:/usr/bin:/bin", "HOME": "/root"})
        return r.stdout.decode("utf-8", "ignore"), r.stderr.decode("utf-8", "ignore"), r.returncode
    except subprocess.TimeoutExpired:
        return "", "timeout", -1
    except Exception as e:
        return "", str(e), -2

def _email(req):
    email = (req.get_json(silent=True) or {}).get("email") or req.args.get("email", "")
    email = email.strip()
    if "@" not in email: return {"ok": False, "err": "need email"}, 400
    if not shutil.which("holehe", path=PY): return {"ok": False, "err": "holehe not installed"}, 503
    out, err, rc = _run([f"{PY}/holehe", email, "--no-color"], timeout=120)
    hits, misses, limited = [], [], 0
    for ln in out.splitlines():
        ln = ln.strip()
        if "[+]" in ln:
            hits.append(ln.replace("[+]", "").strip())
        elif "Rate limit" in ln:
            limited += 1
        elif "[-]" in ln:
            m = re.search(r"([a-z0-9.\-]+\.[a-z]{2,})", ln)
            if m: misses.append(m.group(1))
    return {"ok": True, "email": email, "used": hits, "used_count": len(hits),
            "not_used_count": len(misses), "rate_limited": limited}

def _user(req):
    name = (req.get_json(silent=True) or {}).get("user") or req.args.get("user", "")
    name = name.strip()
    if not name: return {"ok": False, "err": "need username"}, 400
    tool = "maigret" if shutil.which("maigret", path=PY) else ("sherlock" if shutil.which("sherlock", path=PY) else None)
    if not tool: return {"ok": False, "err": "maigret/sherlock not installed"}, 503
    out, err, rc = _run([f"{PY}/{tool}", name, "--no-color", "--timeout", "10"], timeout=180)
    found, seen = [], set()
    BAD = ("avatar", "img", "static", "logo", "themes/", ".png", ".jpg", ".gif",
           "search?", "api/", "s3.amazonaws", "assets.", "cdn.")
    for ln in out.splitlines():
        if "[+]" not in ln: continue
        m = re.search(r"https?://[^\s\]]+", ln)
        if not m: continue
        u = m.group(0)
        if any(b in u.lower() for b in BAD): continue
        if u in seen: continue
        seen.add(u); found.append(u)
    return {"ok": True, "user": name, "tool": tool,
            "found_count": len(found), "found": found[:80]}

def _cap(req):
    return {"ok": True, "tools": {
        "holehe": shutil.which("holehe", path=PY) is not None,
        "maigret": shutil.which("maigret", path=PY) is not None,
        "sherlock": shutil.which("sherlock", path=PY) is not None,
        "phoneinfoga": shutil.which("phoneinfoga", path=PY) is not None}}

register("osint", "OSINT 查询", "邮箱注册站 / 用户名跨平台",
         {"email": _email, "user": _user, "osint_cap": _cap})
