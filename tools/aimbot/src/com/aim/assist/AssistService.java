package com.aim.assist;

import android.accessibilityservice.AccessibilityService;
import android.accessibilityservice.GestureDescription;
import android.graphics.Path;
import android.view.accessibility.AccessibilityEvent;

/**
 * 无障碍服务：唯一职责是往屏幕注入一次点击。
 * 注意 dispatchGesture 产生的事件 deviceId = -1，这是系统级标记，无法从应用层伪造。
 */
public class AssistService extends AccessibilityService {

    private static AssistService inst;

    public static AssistService get() { return inst; }
    public static boolean ready() { return inst != null; }

    @Override
    protected void onServiceConnected() {
        super.onServiceConnected();
        inst = this;
    }

    @Override
    public void onAccessibilityEvent(AccessibilityEvent event) { }

    @Override
    public void onInterrupt() { }

    @Override
    public boolean onUnbind(android.content.Intent intent) {
        inst = null;
        return super.onUnbind(intent);
    }

    /** 在 (x,y) 注入一次短按。分两段路径，避免单点瞬移特征。 */
    public boolean tap(int x, int y) {
        if (x < 0 || y < 0) return false;
        Path p = new Path();
        p.moveTo(x, y);
        p.lineTo(x + 2, y + 1);
        GestureDescription.StrokeDescription s =
                new GestureDescription.StrokeDescription(p, 0, 45);
        GestureDescription g = new GestureDescription.Builder().addStroke(s).build();
        return dispatchGesture(g, null, null);
    }
}
