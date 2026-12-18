import os, re, shutil, subprocess, uuid, threading, json
from . import register

WORK = "/root/workspace/greytoolbox/data/apk"
os.makedirs(WORK, exist_ok=True)
JOBS = {}
KS = {"name": "gtb", "pass": "gtb2024", "alias": "gtb", "file": os.path.join(WORK, "gtb.jks")}

def _ensure_ks():
    if os.path.exists(KS["file"]): return KS["file"]
    subprocess.run(["keytool", "-genkeypair", "-v", "-keystore", KS["file"],
                    "-alias", KS["alias"], "-keyalg", "RSA", "-keysize", "2048",
                    "-validity", "10000", "-storepass", KS["pass"],
                    "-keypass", KS["pass"], "-dname", "CN=gtb"],
                   capture_output=True, timeout=60)
    return KS["file"]

def _sh(cmd, cwd=None, timeout=300):
    r = subprocess.run(cmd, capture_output=True, timeout=timeout, cwd=cwd)
    return r.returncode, r.stdout.decode("utf-8", "ignore"), r.stderr.decode("utf-8", "ignore")

def _info(req):
    path = req.args.get("path") or (req.get_json(silent=True) or {}).get("path", "")
    if not os.path.isfile(path): return {"ok": False, "err": "file not found"}, 404
    rc, o, e = _sh(["aapt2", "dump", "badging", path], timeout=60)
    out = {"ok": True, "file": path, "mb": round(os.path.getsize(path)/1048576, 1)}
    for k, pat in [("package", r"package: name='([^']+)'"),
                   ("versionName", r"versionName='([^']+)'"),
                   ("versionCode", r"versionCode='([^']+)'"),
                   ("sdk", r"sdkVersion:'([^']+)'"),
                   ("targetSdk", r"targetSdkVersion:'([^']+)'")]:
        m = re.search(pat, o)
        if m: out[k] = m.group(1)
    out["permissions"] = re.findall(r"uses-permission: name='([^']+)'", o)[:30]
    return out

def _decompile(req):
    path = (req.get_json(silent=True) or {}).get("path") or req.args.get("path", "")
    if not os.path.isfile(path): return {"ok": False, "err": "file not found"}, 404
    jid = uuid.uuid4().hex[:10]
    outdir = os.path.join(WORK, jid)
    JOBS[jid] = {"id": jid, "state": "running", "dir": outdir}
    def work():
        try:
            rc, o, e = _sh(["apktool", "d", "-f", "-o", outdir, path], timeout=600)
            JOBS[jid]["state"] = "done" if rc == 0 else "failed"
            JOBS[jid]["rc"] = rc
            JOBS[jid]["log"] = (o + e)[-800:]
            if rc == 0:
                smali = [d for d in os.listdir(outdir) if d.startswith("smali")]
                JOBS[jid]["smali_dirs"] = smali
                JOBS[jid]["files"] = sum(len(f) for _, _, f in os.walk(outdir))
        except Exception as ex:
            JOBS[jid]["state"] = "failed"; JOBS[jid]["log"] = str(ex)
    threading.Thread(target=work, daemon=True).start()
    return {"ok": True, "id": jid, "state": "running"}

def _job(req):
    jid = req.args.get("id", "")
    j = JOBS.get(jid)
    if not j: return {"ok": False, "err": "no such job"}, 404
    return {"ok": True, **j}

def _scan(req):
    """在解包目录里找判断点：isVip / isPro / getSubscribed 等"""
    d = req.args.get("dir", "")
    if not os.path.isdir(d): return {"ok": False, "err": "dir not found"}, 404
    pat = re.compile(r"\.method[^\n]*(isVip|isVIP|isPro|isPremium|isMember|isSubscribed|isPurchased|isUnlocked|hasPaid|isVipUser)[^\n]*\n(.*?)\.end method", re.S)
    hits = []
    for root, _, files in os.walk(d):
        if "smali" not in root: continue
        for f in files:
            if not f.endswith(".smali"): continue
            fp = os.path.join(root, f)
            try: txt = open(fp, encoding="utf-8", errors="ignore").read()
            except Exception: continue
            for m in pat.finditer(txt):
                body = m.group(2)
                rets = re.findall(r"return (v\d+|p\d+|0x[0-9a-f]+|[0-9]+)", body)
                hits.append({"file": fp.replace(d, "")[:120],
                             "method": m.group(0).split("\n")[0].strip()[:140],
                             "returns": rets[:4],
                             "loc": txt[:m.start()].count("\n") + 1})
    return {"ok": True, "dir": d, "hits": hits[:60], "count": len(hits)}

def _patch_vip(req):
    """把 isVip 类方法体改成 return true"""
    d = (req.get_json(silent=True) or {}).get("dir") or req.args.get("dir", "")
    if not os.path.isdir(d): return {"ok": False, "err": "dir not found"}, 404
    pat = re.compile(r"(\.method[^\n]*(?:isVip|isVIP|isPro|isPremium|isMember|isSubscribed|isPurchased|isUnlocked|hasPaid)[^\n]*\n)(.*?)(\.end method)", re.S)
    changed = []
    for root, _, files in os.walk(d):
        if "smali" not in root: continue
        for f in files:
            if not f.endswith(".smali"): continue
            fp = os.path.join(root, f)
            try: txt = open(fp, encoding="utf-8", errors="ignore").read()
            except Exception: continue
            new, n = pat.subn(lambda m: m.group(1) + "    .registers 2\n\n    const/4 v0, 0x1\n\n    return v0\n\n" + m.group(3), txt)
            if n:
                open(fp, "w", encoding="utf-8").write(new)
                changed.append({"file": fp.replace(d, ""), "methods": n})
    return {"ok": True, "patched": changed, "count": len(changed)}

def _build(req):
    d = (req.get_json(silent=True) or {}).get("dir") or req.args.get("dir", "")
    if not os.path.isdir(d): return {"ok": False, "err": "dir not found"}, 404
    jid = uuid.uuid4().hex[:10]
    outapk = os.path.join(WORK, f"{jid}.apk")
    JOBS[jid] = {"id": jid, "state": "running", "out": outapk}
    def work():
        try:
            ks = _ensure_ks()
            rc, o, e = _sh(["apktool", "b", d, "-o", outapk], timeout=600)
            if rc != 0:
                JOBS[jid].update(state="failed", log=(o+e)[-600:]); return
            signed = outapk.replace(".apk", "-signed.apk")
            rc2, o2, e2 = _sh(["apksigner", "sign", "--ks", ks, "--ks-pass", f"pass:{KS['pass']}",
                               "--key-pass", f"pass:{KS['pass']}", "--ks-key-alias", KS["alias"],
                               "--out", signed, outapk], timeout=180)
            JOBS[jid].update(state="done" if rc2 == 0 else "failed",
                             out=signed if rc2 == 0 else outapk,
                             mb=round(os.path.getsize(signed)/1048576, 1) if os.path.exists(signed) else 0,
                             log=(o2+e2)[-400:])
        except Exception as ex:
            JOBS[jid].update(state="failed", log=str(ex))
    threading.Thread(target=work, daemon=True).start()
    return {"ok": True, "id": jid, "state": "running"}

def _cap(req):
    return {"ok": True, "tools": {t: shutil.which(t) is not None
            for t in ["apktool", "apksigner", "zipalign", "aapt2", "jadx", "keytool"]}}

register("apk", "APK 逆向", "解包/扫VIP判断/打补丁/回编签名",
         {"apk_info": _info, "apk_d": _decompile, "apk_job": _job,
          "apk_scan": _scan, "apk_patch": _patch_vip, "apk_build": _build, "apk_cap": _cap})
