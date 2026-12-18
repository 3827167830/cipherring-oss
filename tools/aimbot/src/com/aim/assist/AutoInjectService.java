package com.aim.assist;

import android.accessibilityservice.AccessibilityService;
import android.accessibilityservice.GestureDescription;
import android.content.Context;
import android.graphics.Path;
import android.os.Handler;
import android.os.HandlerThread;
import android.view.accessibility.AccessibilityEvent;

import org.json.JSONArray;
import org.json.JSONObject;

import java.io.File;
import java.io.FileInputStream;
import java.io.ByteArrayOutputStream;
import java.nio.charset.StandardCharsets;

/**
 * 自动注入：读 /sdcard/Android/data/.../autoinject.json 或 app 私有目录的脚本，
 * 按步骤循环注入 点击/滑动 到当前屏幕（不依赖画面检测）。
 *
 * 脚本格式（json 数组），示例：
 * [
 *   {"op":"tap","x":540,"y":1200,"delay":300},
 *   {"op":"swipe","x1":300,"y1":1500,"x2":300,"y2":600,"dur":200,"delay":500},
 *   {"op":"tap","x":800,"y":300,"delay":0}
 * ]
 * 坐标使用屏幕物理像素（与 MediaProjection 分辨率一致）。
 *
 * 该服务设 isInst = true 使 AssistService.tap 走它自己的 dispatchGesture。
 */
public class AutoInjectService extends AccessibilityService {

    private static AutoInjectService inst;
    private volatile boolean running = false;
    private HandlerThread th;
    private Handler handler;
    private int repeat = 1;      // 循环次数，0=无限
    private long cycleGap = 300; // 每轮间隔 ms

    public static AutoInjectService get() { return inst; }
    public static boolean ready() { return inst != null; }

    @Override
    protected void onServiceConnected() {
        super.onServiceConnected();
        inst = this;
    }

    @Override
    public void onAccessibilityEvent(AccessibilityEvent e) { }

    @Override
    public void onInterrupt() { }

    @Override
    public boolean onUnbind(android.content.Intent intent) {
        inst = null;
        stopScript();
        return super.onUnbind(intent);
    }

    /** 启动脚本执行（从配置文件读）。返回读到的步骤数，-1 表示失败。 */
    public int startScript(String scriptJson) {
        stopScript();
        try {
            JSONArray arr = new JSONArray(scriptJson);
            final JSONArray steps = arr;
            running = true;
            if (th == null || !th.isAlive()) {
                th = new HandlerThread("auto-inject");
                th.start();
                handler = new Handler(th.getLooper());
            }
            handler.post(new Runnable() { public void run() { runSteps(steps); } });
            return steps.length();
        } catch (Throwable t) {
            return -1;
        }
    }

    public void stopScript() {
        running = false;
        if (handler != null) handler.removeCallbacksAndMessages(null);
    }

    private void runSteps(JSONArray steps) {
        int round = 0;
        while (running) {
            for (int i = 0; i < steps.length() && running; i++) {
                try {
                    JSONObject s = steps.getJSONObject(i);
                    String op = s.optString("op", "tap");
                    if ("tap".equals(op)) {
                        tap(s.optInt("x", 540), s.optInt("y", 960));
                    } else if ("swipe".equals(op)) {
                        swipe(s.optInt("x1", 300), s.optInt("y1", 1500),
                              s.optInt("x2", 300), s.optInt("y2", 600),
                              s.optInt("dur", 200));
                    }
                    long delay = s.optLong("delay", 0);
                    if (delay > 0 && running) {
                        try { Thread.sleep(delay); } catch (InterruptedException ie) { }
                    }
                } catch (Throwable ignore) {
                }
            }
            round++;
            if (repeat > 0 && round >= repeat) break;
            if (running && cycleGap > 0) {
                try { Thread.sleep(cycleGap); } catch (InterruptedException ie) { }
            }
        }
        running = false;
    }

    /** 注入一次点击。 */
    public boolean tap(int x, int y) {
        if (!ready()) return false;
        Path p = new Path();
        p.moveTo(x, y);
        p.lineTo(x + 2, y + 1);
        GestureDescription.StrokeDescription s =
                new GestureDescription.StrokeDescription(p, 0, 45);
        GestureDescription g = new GestureDescription.Builder().addStroke(s).build();
        return dispatchGesture(g, null, null);
    }

    /** 注入一次滑动。 */
    public boolean swipe(int x1, int y1, int x2, int y2, int dur) {
        if (!ready()) return false;
        Path p = new Path();
        p.moveTo(x1, y1);
        p.lineTo(x2, y2);
        GestureDescription.StrokeDescription s =
                new GestureDescription.StrokeDescription(p, 0, Math.max(50, dur));
        GestureDescription g = new GestureDescription.Builder().addStroke(s).build();
        return dispatchGesture(g, null, null);
    }

    /** 从配置文件读取并启动（供外部调用）。 */
    public int startFromFile(File f) {
        try {
            ByteArrayOutputStream bos = new ByteArrayOutputStream();
            FileInputStream fis = new FileInputStream(f);
            byte[] b = new byte[4096];
            int n;
            while ((n = fis.read(b)) > 0) bos.write(b, 0, n);
            fis.close();
            return startScript(new String(bos.toByteArray(), StandardCharsets.UTF_8));
        } catch (Throwable t) {
            return -1;
        }
    }
}
