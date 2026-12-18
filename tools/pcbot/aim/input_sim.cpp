// aim/input_sim.cpp — SendInput 鼠标注入 + 人形平滑移动
#include "input_sim.h"
#include <windows.h>
#include <cmath>
#include <random>

namespace bot {

static std::mt19937 g_rng{std::random_device{}()};

static void sendMouse(bool move, int dx, int dy, bool down, bool up) {
    INPUT in = {};
    in.type = INPUT_MOUSE;
    if (move) {
        in.mi.dx = dx;
        in.mi.dy = dy;
        in.mi.dwFlags |= MOUSEEVENTF_MOVE;
    }
    if (down) in.mi.dwFlags |= MOUSEEVENTF_LEFTDOWN;
    if (up)   in.mi.dwFlags |= MOUSEEVENTF_LEFTUP;
    SendInput(1, &in, sizeof(in));
}

void moveTo(int x, int y) {
    // 绝对坐标：0..65535 映射到主屏
    int sw = GetSystemMetrics(SM_CXSCREEN);
    int sh = GetSystemMetrics(SM_CYSCREEN);
    if (sw <= 0 || sh <= 0) return;
    INPUT in = {};
    in.type = INPUT_MOUSE;
    in.mi.dx = (LONG)(x * 65535.0 / (sw - 1));
    in.mi.dy = (LONG)(y * 65535.0 / (sh - 1));
    in.mi.dwFlags = MOUSEEVENTF_MOVE | MOUSEEVENTF_ABSOLUTE;
    SendInput(1, &in, sizeof(in));
}

void moveRel(int dx, int dy) {
    sendMouse(true, dx, dy, false, false);
}

void leftDown() { sendMouse(false, 0, 0, true, false); }
void leftUp()   { sendMouse(false, 0, 0, false, true); }

void smoothMoveTo(int x, int y, int steps, int jitter) {
    if (steps < 1) steps = 1;
    POINT cur{};
    GetCursorPos(&cur);
    std::uniform_int_distribution<int> jd(-jitter, jitter);
    for (int i = 1; i <= steps; i++) {
        double t = (double)i / steps;
        // 缓动曲线（先快后慢）
        double ease = 1.0 - std::pow(1.0 - t, 2.0);
        int nx = (int)(cur.x + (x - cur.x) * ease) + jd(g_rng);
        int ny = (int)(cur.y + (y - cur.y) * ease) + jd(g_rng);
        moveTo(nx, ny);
        Sleep(std::max(1, 8 / steps));
    }
    moveTo(x, y);
}

} // namespace bot
