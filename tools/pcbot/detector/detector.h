// detector/detector.h — 颜色团块检测（与安卓 aimbot/Detector.java 同逻辑的 C++ 版）
// 输入 BGRA 或 BGR24 屏幕帧，按网格切块找最密目标团，输出命中点均坐标。
#pragma once
#include <cstdint>
#include <vector>

namespace bot {

struct Target {
    int x = -1, y = -1; // 命中点平均坐标（输入帧坐标系）
    int hits = 0;       // 命中像素数
    bool valid() const { return hits > 0 && x >= 0 && y >= 0; }
};

struct DetectorCfg {
    int rMin = 180, rMax = 255;
    int gMin = 0,   gMax = 120;
    int bMin = 0,   bMax = 120;
    int gw = 12, gh = 24;   // 网格
    int step = 4;           // 采样步长
    int minHits = 6;        // 单格最少命中像素
};

class Detector {
public:
    explicit Detector(const DetectorCfg& cfg = DetectorCfg()) : cfg_(cfg) {}

    void setCfg(const DetectorCfg& cfg) { cfg_ = cfg; }

    // px 为 BGR24（每像素3字节，行主序），w×h 为帧尺寸
    Target findBGR(const uint8_t* px, int w, int h) {
        Target out;
        const int n = cfg_.gw * cfg_.gh;
        if ((int)acc_.size() != n) { acc_.assign(n, 0); sumX_.assign(n, 0); sumY_.assign(n, 0); }
        std::fill(acc_.begin(), acc_.end(), 0);
        std::fill(sumX_.begin(), sumX_.end(), 0);
        std::fill(sumY_.begin(), sumY_.end(), 0);

        const int step = cfg_.step;
        for (int y = 0; y < h; y += step) {
            const uint8_t* row = px + (size_t)y * w * 3;
            for (int x = 0; x < w; x += step) {
                const uint8_t* p = row + (size_t)x * 3;
                int b = p[0], g = p[1], r = p[2];
                if (!inRange(r, g, b)) continue;
                int gx = x * cfg_.gw / (w ? w : 1);
                int gy = y * cfg_.gh / (h ? h : 1);
                if (gx >= cfg_.gw) gx = cfg_.gw - 1;
                if (gy >= cfg_.gh) gy = cfg_.gh - 1;
                int idx = gy * cfg_.gw + gx;
                acc_[idx]++; sumX_[idx] += x; sumY_[idx] += y;
            }
        }
        int best = -1, bestHits = cfg_.minHits - 1;
        for (int i = 0; i < n; i++) {
            if (acc_[i] > bestHits) { bestHits = acc_[i]; best = i; }
        }
        if (best >= 0) {
            out.hits = acc_[best];
            out.x = sumX_[best] / acc_[best];
            out.y = sumY_[best] / acc_[best];
        }
        return out;
    }

private:
    bool inRange(int r, int g, int b) const {
        return r >= cfg_.rMin && r <= cfg_.rMax &&
               g >= cfg_.gMin && g <= cfg_.gMax &&
               b >= cfg_.bMin && b <= cfg_.bMax;
    }
    DetectorCfg cfg_;
    std::vector<int> acc_, sumX_, sumY_;
};

} // namespace bot
