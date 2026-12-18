#!/usr/bin/env python3
"""屏幕色块瞄准辅助 —— 与安卓 aimbot/Detector.java 同一判定思路。

抓屏用 mss（Win/mac/Linux 通用），采样判定走 numpy 向量化。
坐标体系：屏幕绝对像素。
"""
import numpy as np


class Detector:
    def __init__(self, r_min=180, r_max=255, g_min=0, g_max=120,
                 b_min=0, b_max=120, step=4, min_hits=6):
        self.r_min, self.r_max = r_min, r_max
        self.g_min, self.g_max = g_min, g_max
        self.b_min, self.b_max = b_min, b_max
        self.step = step
        self.min_hits = min_hits

    def find_bgr(self, frame_bgr):
        """frame_bgr: np.ndarray (h, w, 3) uint8, BGR。返回 (x, y, hits) 或 None。"""
        h, w = frame_bgr.shape[:2]
        if h == 0 or w == 0:
            return None
        sub = frame_bgr[::self.step, ::self.step]
        b = sub[..., 0].astype(np.int16)
        g = sub[..., 1].astype(np.int16)
        r = sub[..., 2].astype(np.int16)
        mask = ((r >= self.r_min) & (r <= self.r_max) &
                (g >= self.g_min) & (g <= self.g_max) &
                (b >= self.b_min) & (b <= self.b_max))
        hits = int(mask.sum())
        if hits < self.min_hits:
            return None
        ys, xs = np.nonzero(mask)
        xs = xs * self.step
        ys = ys * self.step
        return (int(xs.mean()), int(ys.mean()), hits)

    def find_screen(self, full_bgr, cx, cy, half_w, half_h):
        """在全屏帧里取以 (cx,cy) 为中心的 ROI 检测，返回屏幕绝对坐标 (x,y,hits) 或 None。"""
        H, W = full_bgr.shape[:2]
        x0 = max(0, cx - half_w)
        y0 = max(0, cy - half_h)
        x1 = min(W, cx + half_w)
        y1 = min(H, cy + half_h)
        if x1 <= x0 or y1 <= y0:
            return None
        roi = full_bgr[y0:y1, x0:x1]
        res = self.find_bgr(roi)
        if not res:
            return None
        return (x0 + res[0], y0 + res[1], res[2])


if __name__ == "__main__":
    # 自测：黑底 + 红色块(300..360, 200..260)，验证定位到色块中心附近
    W, H = 640, 480
    img = np.zeros((H, W, 3), np.uint8)
    img[200:260, 300:360] = (10, 20, 220)  # BGR 红
    d = Detector()
    r = d.find_bgr(img)
    print("full-frame detect:", r, "(expect ~ (329,229))")
    r2 = d.find_screen(img, 330, 230, 128, 128)
    print("roi detect:", r2, "(expect ~ (329,229))")
    assert r and abs(r[0] - 329) <= 4 and abs(r[1] - 229) <= 4, "full detect off"
    assert r2 and abs(r2[0] - 329) <= 4 and abs(r2[1] - 229) <= 4, "roi detect off"
    # 无目标
    blank = np.zeros((H, W, 3), np.uint8)
    assert d.find_bgr(blank) is None
    # 小目标低于 min_hits 时不报
    tiny = np.zeros((H, W, 3), np.uint8)
    tiny[100:104, 100:104] = (10, 20, 220)
    assert d.find_bgr(tiny) is None
    # 检测耗时基准
    import time
    big = np.zeros((1080, 1920, 3), np.uint8)
    big[500:560, 900:960] = (10, 20, 220)
    t = time.perf_counter()
    for _ in range(50):
        d.find_bgr(big)
    print("1080p detect avg: %.2f ms" % ((time.perf_counter() - t) / 50 * 1000))
    print("SELFTEST OK")
