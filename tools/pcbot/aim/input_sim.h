// aim/input_sim.h — 键鼠输入注入（SendInput）
#pragma once

namespace bot {

// 移动鼠标到绝对屏幕坐标（0..65535 归一化）
void moveTo(int x, int y);
// 相对移动（像素）
void moveRel(int dx, int dy);
// 左键按下/抬起
void leftDown();
void leftUp();
// 人形平滑移动：从当前点分 steps 步插值到目标，带随机抖动
void smoothMoveTo(int x, int y, int steps = 12, int jitter = 1);

} // namespace bot
