#!/usr/bin/env python3
"""灰产工具箱 - 统一服务"""
import os, json, time, threading, collections
from flask import Flask, request, jsonify, send_from_directory
from modules import MODULES
import modules.ocr, modules.phone, modules.media, modules.osint
import modules.download, modules.search, modules.sign, modules.apk, modules.proxy

app = Flask(__name__, static_folder="static")
TOKEN = os.environ.get("GTB_TOKEN", "changeme")
RATE = int(os.environ.get("GTB_RATE", "120"))
PORT = int(os.environ.get("GTB_PORT", "8096"))

_hits = collections.defaultdict(lambda: collections.deque(maxlen=200))

def _rate_ok(ip):
    now = time.time()
    q = _hits[ip]
    while q and now - q[0] > 60: q.popleft()
    if len(q) >= RATE: return False
    q.append(now); return True

@app.before_request
def _guard():
    if request.path.startswith("/static") or request.path == "/":
        return None
    if request.headers.get("X-Token") != TOKEN:
        return jsonify({"ok": False, "err": "bad token"}), 401
    if not _rate_ok(request.remote_addr):
        return jsonify({"ok": False, "err": "rate limited"}), 429
    return None

@app.route("/")
def index():
    return send_from_directory("static", "index.html")

@app.route("/health")
def health():
    return jsonify({"ok": True, "svc": "greytoolbox", "ver": "1.0",
                    "rate": RATE, "modules": len(MODULES),
                    "time": time.strftime("%H:%M:%S")})

@app.route("/api/list")
def api_list():
    return jsonify({"ok": True, "modules": MODULES})

def _dispatch():
    for m in MODULES:
        for name, fn in m["routes"].items():
            if request.path == f"/api/{name}":
                try:
                    r = fn(request)
                    if isinstance(r, tuple): return jsonify(r[0]), r[1]
                    return jsonify(r)
                except Exception as e:
                    return jsonify({"ok": False, "err": f"{type(e).__name__}: {e}"}), 500
    return None

for m in MODULES:
    for name in m["routes"]:
        app.add_url_rule(f"/api/{name}", endpoint=name,
                         view_func=lambda: _dispatch(), methods=["GET", "POST"])

if __name__ == "__main__":
    print(f"[GTB] modules={len(MODULES)} port={PORT}")
    for m in MODULES: print(f"  - {m['name']}: {m['title']} ({len(m['routes'])} routes)")
    app.run(host="0.0.0.0", port=PORT, threaded=True)
