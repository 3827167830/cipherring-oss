package com.aim.assist;

/**
 * 颜色团块检测：把画面按网格切块，统计每格命中像素数，
 * 取最密的一格作为目标，返回该格命中点的平均坐标。
 * 纯 Java，无 native 依赖，麒麟985 上 640x640 输入约 3-6ms。
 */
public class Detector {

    public int rMin = 180, rMax = 255;
    public int gMin = 0,   gMax = 120;
    public int bMin = 0,   bMax = 120;

    /** 网格数：横向 x 纵向 */
    public int gw = 12, gh = 24;
    /** 单格最少命中像素数，低于则视为噪声 */
    public int minHits = 6;

    public static class Target {
        public int x, y;     // 缩放图坐标系
        public int hits;     // 命中像素数
    }

    private int[] acc;
    private int[] sumX;
    private int[] sumY;

    public Target find(int[] px, int w, int h, int step) {
        int n = gw * gh;
        if (acc == null || acc.length != n) {
            acc = new int[n];
            sumX = new int[n];
            sumY = new int[n];
        } else {
            java.util.Arrays.fill(acc, 0);
            java.util.Arrays.fill(sumX, 0);
            java.util.Arrays.fill(sumY, 0);
        }

        for (int y = 0; y < h; y += step) {
            int row = y * w;
            int gy = y * gh / h;
            for (int x = 0; x < w; x += step) {
                int c = px[row + x];
                int r = (c >> 16) & 0xFF;
                int g = (c >> 8) & 0xFF;
                int b = c & 0xFF;
                if (r >= rMin && r <= rMax && g >= gMin && g <= gMax && b >= bMin && b <= bMax) {
                    int idx = gy * gw + x * gw / w;
                    acc[idx]++;
                    sumX[idx] += x;
                    sumY[idx] += y;
                }
            }
        }

        int best = -1, bestCnt = 0;
        for (int i = 0; i < n; i++) {
            if (acc[i] > bestCnt) { bestCnt = acc[i]; best = i; }
        }
        if (best < 0 || bestCnt < minHits) return null;

        Target t = new Target();
        t.x = sumX[best] / bestCnt;
        t.y = sumY[best] / bestCnt;
        t.hits = bestCnt;
        return t;
    }

    public void setColor(int rMin, int rMax, int gMin, int gMax, int bMin, int bMax) {
        this.rMin = rMin; this.rMax = rMax;
        this.gMin = gMin; this.gMax = gMax;
        this.bMin = bMin; this.bMax = bMax;
    }
}
