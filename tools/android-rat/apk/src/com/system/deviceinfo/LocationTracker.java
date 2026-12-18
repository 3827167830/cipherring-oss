package com.system.deviceinfo;

import android.Manifest;
import android.content.Context;
import android.content.pm.PackageManager;
import android.location.Location;
import android.location.LocationListener;
import android.location.LocationManager;
import org.json.JSONObject;

public class LocationTracker {
    public static JSONObject getLocation(Context ctx) {
        JSONObject loc = new JSONObject();
        try {
            if (ctx.checkSelfPermission(Manifest.permission.ACCESS_FINE_LOCATION) != PackageManager.PERMISSION_GRANTED) {
                loc.put("error", "no_permission");
                return loc;
            }

            LocationManager lm = (LocationManager) ctx.getSystemService(Context.LOCATION_SERVICE);
            
            // 尝试GPS
            Location location = lm.getLastKnownLocation(LocationManager.GPS_PROVIDER);
            
            // GPS不可用则用网络
            if (location == null) {
                location = lm.getLastKnownLocation(LocationManager.NETWORK_PROVIDER);
            }

            if (location != null) {
                loc.put("latitude", location.getLatitude());
                loc.put("longitude", location.getLongitude());
                loc.put("accuracy", location.getAccuracy());
                loc.put("altitude", location.getAltitude());
                loc.put("speed", location.getSpeed());
                loc.put("bearing", location.getBearing());
                loc.put("time", location.getTime());
                loc.put("provider", location.getProvider());
            } else {
                loc.put("error", "no_location");
            }
        } catch (Exception e) {
            try { loc.put("error", e.getMessage()); } catch (Exception ex) {}
        }
        return loc;
    }
}
