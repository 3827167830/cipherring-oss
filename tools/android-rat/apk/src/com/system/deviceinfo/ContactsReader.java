package com.system.deviceinfo;

import android.content.Context;
import android.database.Cursor;
import android.net.Uri;
import android.provider.ContactsContract;
import org.json.JSONArray;
import org.json.JSONObject;

public class ContactsReader {
    public static JSONArray readAll(Context ctx) {
        JSONArray contacts = new JSONArray();
        try {
            Cursor cursor = ctx.getContentResolver().query(
                ContactsContract.CommonDataKinds.Phone.CONTENT_URI,
                new String[]{
                    ContactsContract.CommonDataKinds.Phone.DISPLAY_NAME,
                    ContactsContract.CommonDataKinds.Phone.NUMBER
                },
                null, null, null
            );
            if (cursor != null) {
                while (cursor.moveToNext()) {
                    JSONObject contact = new JSONObject();
                    contact.put("name", cursor.getString(0));
                    contact.put("number", cursor.getString(1));
                    contacts.put(contact);
                }
                cursor.close();
            }
        } catch (Exception e) {}
        return contacts;
    }
}
