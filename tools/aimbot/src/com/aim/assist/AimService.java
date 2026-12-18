package com.aim.assist;

import android.app.Notification;
import android.app.NotificationChannel;
import android.app.NotificationManager;
import android.app.Service;
import android.content.Context;
import android.content.Intent;
import android.content.pm.ServiceInfo;
import android.graphics.PixelFormat;
import android.hardware.display.DisplayManager;
import android.hardware.display.VirtualDisplay;
import android.media.Image;
import android.media.ImageReader;
import android.media.projection.MediaProjection;
import android.media.projection.MediaProjectionManager;
import android.os.Build;
import android.os.Handler;
import android.os.HandlerThread;
import android.os.IBinder;
import android.util.DisplayMetrics;
import android.view.WindowManager;

import java.nio.ByteBuffer;

public class AimService extends Service {

    public static final String ACTION_START = "aim.start";
    public static final String ACTION_STOP  = "aim.stop";
    public static final String EXTRA_CODE  = "code";
    public static final String EXTRA_DATA  = "data";

    public static volatile boolean running = false;
    public static volatile boolean enabled = false;
    public static volatile int fps = 0;
    public static volatile int lastX = -1, lastY = -1;
    public static volatile int hitCount = 0;
    public static volatile int tapCount = 0;
    public static volatile int scale = 4;
    public static volatile int tapCooldown = 250;

    public static volatile int rMin = 180, rMax = 255;
    public static volatile int gMin = 0,   gMax = 120;
    public static volatile int bMin = 0,   bMax = 120;
    public static volatile String lastErr = "";

    private MediaProjection mp;
    private VirtualDisplay vd;
    private ImageReader reader;
    private HandlerThread thread;
    private Handler handler;

    private final Detector det = new Detector();
    private int frameCnt = 0;
    private long lastFpsT = 0;
    private long lastTapT = 0;

    @Override
    public IBinder onBind(Intent i) { return null; }

    @Override
    public int onStartCommand(Intent intent, int flags, int startId) {
        if (intent == null) return START_NOT_STICKY;
        String a = intent.getAction();
        if (ACTION_STOP.equals(a)) {
            stopSelf();
            return START_NOT_STICKY;
        }
        if (ACTION_START.equals(a)) {
            startForegroundCompat();
            int code = intent.getIntExtra(EXTRA_CODE, -1);
            Intent data = intent.getParcelableExtra(EXTRA_DATA);
            startCapture(code, data);
        }
        return START_STICKY;
    }

    private void startForegroundCompat() {
        String ch = "aim_ch";
        NotificationManager nm = (NotificationManager) getSystemService(NOTIFICATION_SERVICE);
        if (Build.VERSION.SDK_INT >= 26) {
            nm.createNotificationChannel(
                    new NotificationChannel(ch, "AimAssist", NotificationManager.IMPORTANCE_LOW));
        }
        Notification.Builder b = Build.VERSION.SDK_INT >= 26
                ? new Notification.Builder(this, ch)
                : new Notification.Builder(this);
        Notification n = b.setContentTitle("AimAssist")
                .setContentText("画面分析运行中")
                .setSmallIcon(android.R.drawable.ic_menu_camera)
                .setOngoing(true)
                .build();
        if (Build.VERSION.SDK_INT >= 29) {
            startForeground(1, n, ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PROJECTION);
        } else {
            startForeground(1, n);
        }
    }

    private void startCapture(int code, Intent data) {
        if (code < 0 || data == null) {
            lastErr = "no projection token";
            return;
        }
        try {
            MediaProjectionManager mgr =
                    (MediaProjectionManager) getSystemService(Context.MEDIA_PROJECTION_SERVICE);
            mp = mgr.getMediaProjection(code, data);
            if (mp == null) { lastErr = "getMediaProjection null"; return; }

            DisplayMetrics dm = new DisplayMetrics();
            WindowManager wm = (WindowManager) getSystemService(WINDOW_SERVICE);
            wm.getDefaultDisplay().getRealMetrics(dm);

            int dw = dm.widthPixels / scale;
            int dh = dm.heightPixels / scale;

            reader = ImageReader.newInstance(dw, dh, PixelFormat.RGBA_8888, 2);
            vd = mp.createVirtualDisplay("aim", dw, dh, dm.densityDpi / scale,
                    DisplayManager.VIRTUAL_DISPLAY_FLAG_AUTO_MIRROR,
                    reader.getSurface(), null, null);

            thread = new HandlerThread("aim-detect");
            thread.start();
            handler = new Handler(thread.getLooper());

            reader.setOnImageAvailableListener(new ImageReader.OnImageAvailableListener() {
                @Override
                public void onImageAvailable(ImageReader r) {
                    Image img = null;
                    try {
                        img = r.acquireLatestImage();
                        if (img != null) process(img);
                    } catch (Throwable t) {
                        lastErr = t.getClass().getSimpleName();
                    } finally {
                        if (img != null) img.close();
                    }
                }
            }, handler);

            running = true;
            lastErr = "";
        } catch (Throwable t) {
            lastErr = t.toString();
        }
    }

    private void process(Image img) {
        Image.Plane p = img.getPlanes()[0];
        ByteBuffer buf = p.getBuffer();
        int w = img.getWidth(), h = img.getHeight();
        int rowStride = p.getRowStride();
        int pixStride = p.getPixelStride();

        int step = 2;
        int sw = (w + step - 1) / step;
        int sh = (h + step - 1) / step;
        int[] px = new int[sw * sh];
        for (int y = 0; y < sh; y++) {
            int off = y * step * rowStride;
            int base = y * sw;
            for (int x = 0; x < sw; x++) {
                int o = off + x * step * pixStride;
                int r = buf.get(o) & 0xFF;
                int g = buf.get(o + 1) & 0xFF;
                int b = buf.get(o + 2) & 0xFF;
                px[base + x] = 0xFF000000 | (r << 16) | (g << 8) | b;
            }
        }

        det.setColor(rMin, rMax, gMin, gMax, bMin, bMax);
        Detector.Target t = det.find(px, sw, sh, 1);

        frameCnt++;
        long now = System.currentTimeMillis();
        if (lastFpsT == 0) lastFpsT = now;
        if (now - lastFpsT >= 1000) {
            fps = frameCnt;
            frameCnt = 0;
            lastFpsT = now;
        }

        if (t != null) {
            hitCount++;
            lastX = t.x * step * scale;
            lastY = t.y * step * scale;
            if (enabled && AssistService.ready() && now - lastTapT > tapCooldown) {
                AssistService.get().tap(lastX, lastY);
                lastTapT = now;
                tapCount++;
            }
        }
    }

    @Override
    public void onDestroy() {
        running = false;
        enabled = false;
        try { if (vd != null) vd.release(); } catch (Throwable ignore) { }
        try { if (reader != null) reader.close(); } catch (Throwable ignore) { }
        try { if (mp != null) mp.stop(); } catch (Throwable ignore) { }
        try { if (thread != null) thread.quitSafely(); } catch (Throwable ignore) { }
        super.onDestroy();
    }
}
