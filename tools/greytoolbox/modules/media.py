import os, subprocess, shutil
from . import register

def _check(req):
    ok = shutil.which("yt-dlp") is not None
    return {"ok": True, "installed": ok,
            "hint": "" if ok else "pip install yt-dlp"}

def _info(req):
    url = (req.get_json(silent=True) or {}).get("url") or req.args.get("url", "")
    if not url: return {"ok": False, "err": "need url"}, 400
    if not shutil.which("yt-dlp"):
        return {"ok": False, "err": "yt-dlp not installed"}, 503
    try:
        r = subprocess.run(["yt-dlp", "-J", "--no-warnings", url],
                           capture_output=True, timeout=60)
        if r.returncode != 0:
            return {"ok": False, "err": r.stderr.decode()[-300:]}, 500
        import json
        j = json.loads(r.stdout.decode())
        return {"ok": True, "title": j.get("title"),
                "duration": j.get("duration"),
                "uploader": j.get("uploader"),
                "thumb": j.get("thumbnail"),
                "formats": len(j.get("formats") or [])}
    except Exception as e:
        return {"ok": False, "err": str(e)}, 500

register("media", "视频下载", "yt-dlp 解析与下载（B站/YouTube/抖音）",
         {"media_check": _check, "media_info": _info})
