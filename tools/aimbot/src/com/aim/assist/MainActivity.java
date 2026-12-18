package com.aim.assist;

import android.app.Activity;
import android.content.Intent;
import android.media.projection.MediaProjectionManager;
import android.os.Build;
import android.os.Bundle;
import android.os.Handler;
import android.provider.Settings;
import android.view.View;
import android.widget.Button;
import android.widget.CheckBox;
import android.widget.LinearLayout;
import android.widget.ScrollView;
import android.widget.SeekBar;
import android.widget.TextView;

public class MainActivity extends Activity {

    private static final int REQ_PROJ = 1001;

    private MediaProjectionManager mpm;
    private Intent projData;
    private int projCode = -1;

    private TextView tvState, tvFps, tvPos, tvHit, tvTap, tvCfg;
    private CheckBox cbInject;
    private SeekBar sbR, sbG, sbB;

    private final Handler ui = new Handler();

    @Override
    protected void onCreate(Bundle b) {
        super.onCreate(b);
        mpm = (MediaProjectionManager) getSystemService(MEDIA_PROJECTION_SERVICE);

        ScrollView sv = new ScrollView(this);
        LinearLayout ll = new LinearLayout(this);
        ll.setOrientation(LinearLayout.VERTICAL);
        ll.setPadding(36, 56, 36, 56);
        sv.addView(ll);

        TextView title = new TextView(this);
        title.setText("AimAssist v1.0");
        title.setTextSize(24);
        ll.addView(title);

        tvState = new TextView(this);
        tvState.setText("未启动");
        tvState.setTextSize(15);
        tvState.setPadding(0, 10, 0, 10);
        ll.addView(tvState);

        tvFps = addTv(ll, "FPS: -");
        tvPos = addTv(ll, "坐标: -");
        tvHit = addTv(ll, "命中帧: 0");
        tvTap = addTv(ll, "注入次数: 0");

        addBtn(ll, "① 授权录屏", new View.OnClickListener() {
            public void onClick(View v) {
                startActivityForResult(mpm.createScreenCaptureIntent(), REQ_PROJ);
            }
        });

        addBtn(ll, "② 开启无障碍服务", new View.OnClickListener() {
            public void onClick(View v) {
                startActivity(new Intent(Settings.ACTION_ACCESSIBILITY_SETTINGS));
            }
        });

        addBtn(ll, "③ 开始抓帧", new View.OnClickListener() {
            public void onClick(View v) { startSvc(); }
        });

        addBtn(ll, "停止", new View.OnClickListener() {
            public void onClick(View v) { stopSvc(); }
        });

        cbInject = new CheckBox(this);
        cbInject.setText("自动注入点击");
        cbInject.setTextSize(16);
        ll.addView(cbInject);

        tvCfg = addTv(ll, "");
        sbR = addSb(ll, "R 下限", 180);
        sbG = addSb(ll, "G 上限", 120);
        sbB = addSb(ll, "B 上限", 120);

        TextView tip = new TextView(this);
        tip.setTextSize(12);
        tip.setPadding(0, 20, 0, 0);
        tip.setText("用法：先在靶场停住不动，点①②③；"
                + "然后拖滑块直到「命中帧」稳定跳动、坐标压在靶子上。"
                + "调好后勾选自动注入。");
        ll.addView(tip);

        setContentView(sv);
        refreshCfg();
        ui.post(updater);
    }

    private TextView addTv(LinearLayout p, String s) {
        TextView t = new TextView(this);
        t.setText(s);
        t.setTextSize(14);
        t.setPadding(0, 4, 0, 4);
        p.addView(t);
        return t;
    }

    private void addBtn(LinearLayout p, String s, View.OnClickListener l) {
        Button b = new Button(this);
        b.setText(s);
        b.setTextSize(16);
        b.setOnClickListener(l);
        LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT);
        lp.topMargin = 14;
        p.addView(b, lp);
    }

    private SeekBar addSb(LinearLayout p, final String name, int def) {
        TextView t = new TextView(this);
        t.setText(name + ": " + def);
        t.setTextSize(13);
        t.setPadding(0, 10, 0, 0);
        p.addView(t);

        SeekBar sb = new SeekBar(this);
        sb.setMax(255);
        sb.setProgress(def);
        final TextView lab = t;
        sb.setOnSeekBarChangeListener(new SeekBar.OnSeekBarChangeListener() {
            public void onProgressChanged(SeekBar s, int v, boolean u) {
                lab.setText(name + ": " + v);
                refreshCfg();
            }
            public void onStartTrackingTouch(SeekBar s) { }
            public void onStopTrackingTouch(SeekBar s) { }
        });
        p.addView(sb);
        return sb;
    }

    private void refreshCfg() {
        AimService.rMin = sbR.getProgress();
        AimService.gMax = sbG.getProgress();
        AimService.bMax = sbB.getProgress();
        tvCfg.setText("阈值  R≥" + AimService.rMin
                + "  G≤" + AimService.gMax
                + "  B≤" + AimService.bMax);
    }

    private void startSvc() {
        if (projData == null) {
            tvState.setText("先做第①步：授权录屏");
            return;
        }
        Intent i = new Intent(this, AimService.class);
        i.setAction(AimService.ACTION_START);
        i.putExtra(AimService.EXTRA_CODE, projCode);
        i.putExtra(AimService.EXTRA_DATA, projData);
        if (Build.VERSION.SDK_INT >= 26) startForegroundService(i);
        else startService(i);
        tvState.setText("服务启动中…");
    }

    private void stopSvc() {
        Intent i = new Intent(this, AimService.class);
        i.setAction(AimService.ACTION_STOP);
        startService(i);
        stopService(new Intent(this, AimService.class));
        cbInject.setChecked(false);
        tvState.setText("已停止");
    }

    @Override
    protected void onActivityResult(int req, int res, Intent data) {
        super.onActivityResult(req, res, data);
        if (req == REQ_PROJ) {
            if (res == RESULT_OK && data != null) {
                projData = data;
                projCode = res;
                tvState.setText("录屏已授权");
            } else {
                tvState.setText("录屏授权被拒绝");
            }
        }
    }

    private final Runnable updater = new Runnable() {
        public void run() {
            AimService.enabled = cbInject.isChecked();
            tvFps.setText("FPS: " + AimService.fps);
            tvPos.setText("坐标: " + AimService.lastX + ", " + AimService.lastY);
            tvHit.setText("命中帧: " + AimService.hitCount);
            tvTap.setText("注入次数: " + AimService.tapCount);
            if (AimService.lastErr != null && !AimService.lastErr.isEmpty()) {
                tvState.setText("错误: " + AimService.lastErr);
            } else if (AimService.running) {
                tvState.setText("运行中" + (AssistService.ready()
                        ? " · 无障碍就绪" : " · 无障碍未开"));
            }
            ui.postDelayed(this, 300);
        }
    };
}
