// aim/screen_capture.h — Windows 屏幕抓帧（以目标窗口客户区为中心截取）
#pragma once
#include <windows.h>
#include <cstdint>
#include <vector>
#include <string>

namespace bot {

struct Frame {
    int w = 0, h = 0;
    std::vector<uint8_t> bgr; // BGR24
    int ox = 0, oy = 0;       // 帧左上角在屏幕上的坐标
};

class ScreenCapture {
public:
    // 抓取以 (cx,cy) 为中心、半宽 hw、半高 hh 的区域
    bool grab(int cx, int cy, int hw, int hh, Frame& out);
private:
    HDC screenDC_ = nullptr;
    std::vector<uint8_t> tmp_;
};

} // namespace bot
