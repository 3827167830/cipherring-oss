#!/usr/bin/env python3
"""电脑端色块瞄准辅助（Pixel Aim Assist）—— 自用本地测试工具。

流程：mss 截屏 → Detector 找色块目标 → 平滑移动鼠标/点击注入。
仅用于你本机对自控画面做算法验证；对网络游戏使用可能违反服务条款，自担风险。

用法：
  python3 aim_pc.py              # 用默认配置启动
  python3 aim_pc.py --dry-run    # 只检测不注入（安全模式，打印目标）
  python3 aim_pc.py --fps 30 --roi 160
"""
import argparse
import ctypes
import json
import os
import sys
import time
import threading

import numpy as np

from detector import Detector

try:
    import mss
    HAS_MSS = True
except Exception:
    HAS_MSS = False


# ---------------- 配置 ----------------
DEFAULT_CFG = {
    "fps": 15,                # 循环频率
    "roi_half": 160,          # 以鼠标为中心的检测半宽（像素）
    "r_min": 180, "r_max": 255,
    "g_min": 0,   "g_max": 120,
    "b_min": 0,   "b_max": 120,
    "step": 4,
    "min_hits": 6,
    "smooth_steps": 12,       # 移动插值步数
    "jitter": 1,              # 抖动像素
    "tap": False,             # 是否命中后左键点击
    "tap_cooldown": 0.25,     # 点击冷却（秒）
    "offset_y": 0,            # 瞄准偏移（打头可设负值）
    "enabled": True,
    "hotkey_toggle": "F8",    # 开关热键（暂停/恢复）
}


def load_cfg(path):
    cfg = dict(DEFAULT_CFG)
    if path and os.path.exists(path):
        with open(path, "r", encoding="utf-8") as f:
            cfg.update(json.load(f))
    return cfg


# ---------------- 输入注入（ctypes，Windows 用 SendInput；其他平台降级为静默）----------------
class InputInjector:
    def __init__(self):
        self.ok = False
        self.user32 = None
        try:
            self.user32 = ctypes.windll.user32
            self.ok = True
        except Exception:
            self.ok = False

    def cursor_pos(self):
        if self.ok:
            pt = (ctypes.c_long * 2)()
            self.user32.GetCursorPos(pt)
            return int(pt[0]), int(pt[1])
        return (0, 0)

    def move_rel(self, dx, dy):
        if not self.ok or (dx == 0 and dy == 0):
            return
        self.user32.mouse_event(1, int(dx), int(dy), 0, 0)  # MOUSEEVENTF_MOVE=1

    def left_click(self):
        if not self.ok:
            return
        self.user32.mouse_event(2, 0, 0, 0, 0)   # LEFTDOWN=2
        self.user32.mouse_event(4, 0, 0, 0, 0)   # LEFTUP=4


def smooth_move_to(inj, tx, ty, steps, jitter):
    """从当前光标平滑移动到 (tx,ty)，带缓动与抖动。"""
    import random
    sx, sy = inj.cursor_pos()
    for i in range(1, steps + 1):
        t = i / steps
        ease = 1.0 - (1.0 - t) ** 2
        nx = sx + (tx - sx) * ease + random.randint(-jitter, jitter)
        ny = sy + (ty - sy) * ease + random.randint(-jitter, jitter)
        cx, cy = inj.cursor_pos()
        inj.move_rel(int(nx - cx), int(ny - cy))
        time.sleep(0.008)


# ---------------- 主程序 ----------------
class AimBot:
    def __init__(self, cfg, dry_run=False):
        self.cfg = cfg
        self.dry_run = dry_run
        self.detector = Detector(
            cfg["r_min"], cfg["r_max"], cfg["g_min"], cfg["g_max"],
            cfg["b_min"], cfg["b_max"], cfg["step"], cfg["min_hits"])
        self.inj = InputInjector()
        self.running = False
        self.last_tap = 0.0
        self.stats = {"frames": 0, "hits": 0, "taps": 0, "fps": 0.0}

    def run(self):
        if not HAS_MSS:
            print("需要 mss 库：pip install mss", file=sys.stderr)
            return
        self.running = True
        interval = 1.0 / max(1, self.cfg["fps"])
        half = self.cfg["roi_half"]
        sct = mss.mss()
        last_t = time.perf_counter()
        n = 0
        print(f"[aim_pc] start fps={self.cfg['fps']} roi±{half} dry_run={self.dry_run} "
              f"inject_ok={self.inj.ok}")
        try:
            while self.running:
                t0 = time.perf_counter()
                mx, my = self.inj.cursor_pos()
                reg = {"left": max(0, mx - half), "top": max(0, my - half),
                       "width": half * 2, "height": half * 2}
                shot = sct.grab(reg)
                frame = np.frombuffer(shot.rgb, dtype=np.uint8).reshape(shot.height, shot.width, 3)
                # mss 给 RGB → 转 BGR 供 detector 用（BGR = 反向通道）
                frame = frame[:, :, ::-1]

                target = self.detector.find_bgr(frame)
                self.stats["frames"] += 1
                if target:
                    tx = reg["left"] + target[0]
                    ty = reg["top"] + target[1] + self.cfg["offset_y"]
                    self.stats["hits"] += 1
                    if self.dry_run:
                        print(f"[hit] screen=({tx},{ty}) hits={target[2]}")
                    else:
                        smooth_move_to(self.inj, tx, ty,
                                       self.cfg["smooth_steps"], self.cfg["jitter"])
                        if self.cfg["tap"] and time.time() - self.last_tap >= self.cfg["tap_cooldown"]:
                            self.inj.left_click()
                            self.stats["taps"] += 1
                            self.last_tap = time.time()
                n += 1
                if t0 - last_t >= 1.0:
                    self.stats["fps"] = n / (t0 - last_t)
                    n = 0
                    last_t = t0
                dt = time.perf_counter() - t0
                if dt < interval:
                    time.sleep(interval - dt)
        except KeyboardInterrupt:
            pass
        finally:
            print(f"[aim_pc] stop. stats={self.stats}")


def main():
    ap = argparse.ArgumentParser()
    ap.add_argument("--config", default=None, help="json 配置文件")
    ap.add_argument("--fps", type=int, default=None)
    ap.add_argument("--roi", type=int, default=None, help="检测半宽像素")
    ap.add_argument("--tap", action="store_true", help="命中后自动点击")
    ap.add_argument("--dry-run", action="store_true", help="只检测不注入")
    args = ap.parse_args()

    cfg = load_cfg(args.config)
    if args.fps: cfg["fps"] = args.fps
    if args.roi: cfg["roi_half"] = args.roi
    if args.tap: cfg["tap"] = True

    if not HAS_MSS:
        print("mss 未安装，请 pip install mss Pillow numpy", file=sys.stderr)
        sys.exit(1)
    AimBot(cfg, dry_run=args.dry_run).run()


if __name__ == "__main__":
    main()
