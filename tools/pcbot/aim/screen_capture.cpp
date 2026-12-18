// aim/screen_capture.cpp — GDI BitBlt 抓帧
#include "screen_capture.h"
#include <algorithm>

namespace bot {

bool ScreenCapture::grab(int cx, int cy, int hw, int hh, Frame& out) {
    const int x0 = cx - hw, y0 = cy - hh;
    const int w = hw * 2, h = hh * 2;
    if (w <= 0 || h <= 0) return false;

    if (!screenDC_) screenDC_ = GetDC(nullptr);
    HDC memDC = CreateCompatibleDC(screenDC_);
    if (!memDC) return false;
    BITMAPINFO bmi = {};
    bmi.bmiHeader.biSize = sizeof(BITMAPINFOHEADER);
    bmi.bmiHeader.biWidth = w;
    bmi.bmiHeader.biHeight = -h; // top-down
    bmi.bmiHeader.biPlanes = 1;
    bmi.bmiHeader.biBitCount = 32;
    bmi.bmiHeader.biCompression = BI_RGB;

    void* bits = nullptr;
    HBITMAP bmp = CreateDIBSection(memDC, &bmi, DIB_RGB_COLORS, &bits, nullptr, 0);
    if (!bmp) { DeleteDC(memDC); return false; }
    HGDIOBJ old = SelectObject(memDC, bmp);

    BitBlt(memDC, 0, 0, w, h, screenDC_, x0, y0, SRCCOPY);
    GdiFlush();

    out.w = w; out.h = h; out.ox = x0; out.oy = y0;
    out.bgr.resize((size_t)w * h * 3);
    const uint8_t* src = (const uint8_t*)bits; // BGRA
    for (int i = 0, n = w * h; i < n; i++) {
        out.bgr[(size_t)i * 3 + 0] = src[(size_t)i * 4 + 0];
        out.bgr[(size_t)i * 3 + 1] = src[(size_t)i * 4 + 1];
        out.bgr[(size_t)i * 3 + 2] = src[(size_t)i * 4 + 2];
    }

    SelectObject(memDC, old);
    DeleteObject(bmp);
    DeleteDC(memDC);
    return true;
}

} // namespace bot
