import io, time, base64
import ddddocr
from . import register

_ocr = ddddocr.DdddOcr(show_ad=False)
_slide = ddddocr.DdddOcr(det=False, ocr=False, show_ad=False)
_det = ddddocr.DdddOcr(det=True, ocr=False, show_ad=False)

def _img(req, field="image"):
    if field in req.files: return req.files[field].read()
    b = (req.get_json(silent=True) or {}).get(field) or req.form.get(field)
    if not b: return None
    if isinstance(b, str):
        if b.startswith("data:"): b = b.split(",", 1)[-1]
        try: return base64.b64decode(b)
        except Exception: return None
    return None

def _ocr_route(req):
    raw = _img(req)
    if not raw: return {"ok": False, "err": "no image"}, 400
    t = time.time()
    txt = _ocr.classification(raw)
    return {"ok": True, "text": txt, "ms": int((time.time()-t)*1000)}

def _slide_route(req):
    bg, fg = _img(req, "bg"), _img(req, "fg")
    if not bg or not fg: return {"ok": False, "err": "need bg+fg"}, 400
    t = time.time()
    r = _slide.slide_match(fg, bg, simple_target=True)
    tx = r.get("target", [0, 0])[0]
    from PIL import Image
    fw = Image.open(io.BytesIO(fg)).size[0]
    return {"ok": True, "x": max(0, tx - fw), "raw_x": tx, "fg_w": fw,
            "confidence": round(float(r.get("confidence", 0)), 4),
            "ms": int((time.time()-t)*1000)}

def _det_route(req):
    raw = _img(req)
    if not raw: return {"ok": False, "err": "no image"}, 400
    boxes = _det.detection(raw)
    return {"ok": True, "boxes": boxes, "count": len(boxes)}

register("ocr", "验证码识别", "文字/滑块/点选，ddddocr 引擎",
         {"ocr": _ocr_route, "slide": _slide_route, "det": _det_route})
