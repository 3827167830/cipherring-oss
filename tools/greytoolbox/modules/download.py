import os, re, time, uuid, subprocess, threading, shutil
from . import register

PY = "/opt/python/bin"
DL = "/root/workspace/greytoolbox/data/dl"
os.makedirs(DL, exist_ok=True)
JOBS = {}

def _start(req):
    url = (req.get_json(silent=True) or {}).get("url") or req.args.get("url", "")
    url = url.strip()
    if not url.startswith("http"): return {"ok": False, "err": "need http url"}, 400
    jid = uuid.uuid4().hex[:12]
    JOBS[jid] = {"id": jid, "url": url, "state": "running", "pct": 0, "file": None,
                 "started": time.time(), "log": []}
    def work():
        j = JOBS[jid]
        out_tpl = os.path.join(DL, jid + ".%(ext)s")
        cmd = [f"{PY}/yt-dlp", "-o", out_tpl, "--no-playlist", "--newline",
               "--no-warnings", "-f", "bv*+ba/b", "--merge-output-format", "mp4", url]
        try:
            p = subprocess.Popen(cmd, stdout=subprocess.PIPE, stderr=subprocess.STDOUT,
                                 env={"PATH": f"{PY}:/usr/bin:/bin", "HOME": "/root"})
            for raw in p.stdout:
                ln = raw.decode("utf-8", "ignore").strip()
                j["log"].append(ln[-160:])
                m = re.search(r"(\d+\.\d+)%", ln)
                if m: j["pct"] = float(m.group(1))
            p.wait()
            files = [f for f in os.listdir(DL) if f.startswith(jid)]
            if files:
                j["file"] = files[0]
                j["size"] = os.path.getsize(os.path.join(DL, files[0]))
                j["state"] = "done"
            else:
                j["state"] = "failed"
        except Exception as e:
            j["state"] = "failed"; j["log"].append(str(e))
    threading.Thread(target=work, daemon=True).start()
    return {"ok": True, "id": jid, "state": "running"}

def _status(req):
    jid = req.args.get("id", "")
    j = JOBS.get(jid)
    if not j: return {"ok": False, "err": "no such job"}, 404
    r = dict(j)
    if len(r["log"]) > 6: r["log"] = r["log"][-6:]
    return {"ok": True, **r}

def _files(req):
    out = []
    for f in sorted(os.listdir(DL), reverse=True)[:30]:
        fp = os.path.join(DL, f)
        if os.path.isfile(fp):
            out.append({"name": f, "mb": round(os.path.getsize(fp)/1048576, 1)})
    return {"ok": True, "dir": DL, "files": out}

register("download", "视频下载", "yt-dlp 后台下载，查进度",
         {"dl_start": _start, "dl_status": _status, "dl_files": _files})
