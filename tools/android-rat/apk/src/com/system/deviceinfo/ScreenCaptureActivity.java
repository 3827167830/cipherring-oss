package com.system.deviceinfo;

import android.app.Activity;
import android.content.Context;
import android.content.Intent;
import android.media.projection.MediaProjectionManager;
import android.os.Bundle;

public class ScreenCaptureActivity extends Activity {
    private static final int REQUEST_CODE = 1001;

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        MediaProjectionManager mpm = (MediaProjectionManager)
                getSystemService(Context.MEDIA_PROJECTION_SERVICE);
        startActivityForResult(mpm.createScreenCaptureIntent(), REQUEST_CODE);
    }

    @Override
    protected void onActivityResult(int requestCode, int resultCode, Intent data) {
        if (requestCode == REQUEST_CODE) {
            if (resultCode == RESULT_OK && data != null) {
                // 授权成功，把 result 交给前台服务持有
                Intent svc = new Intent(this, ScreenCaptureService.class);
                svc.setAction("START_CAPTURE");
                svc.putExtra("resultCode", resultCode);
                svc.putExtra("data", data);
                if (android.os.Build.VERSION.SDK_INT >= android.os.Build.VERSION_CODES.O) {
                    startForegroundService(svc);
                } else {
                    startService(svc);
                }
            } else {
                // 用户拒绝授权，通知服务标记失败
                Intent svc = new Intent(this, ScreenCaptureService.class);
                svc.setAction("DENIED");
                startService(svc);
            }
        }
        finish();
    }
}
