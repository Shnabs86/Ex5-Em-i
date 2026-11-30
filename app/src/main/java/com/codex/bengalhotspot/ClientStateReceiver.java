package com.codex.bengalhotspot;

import android.content.BroadcastReceiver;
import android.content.Context;
import android.content.Intent;
import android.content.SharedPreferences;

import org.json.JSONObject;

import java.util.Locale;

public final class ClientStateReceiver extends BroadcastReceiver {
    static final String ACTION_HOSTAPD_EVENT = "com.codex.bengalhotspot.CLIENT_STATE_CHANGED";
    static final String ACTION_REFRESH_UI = "com.codex.bengalhotspot.CLIENT_STATE_REFRESH";

    @Override public void onReceive(Context context, Intent intent) {
        if (intent == null || !ACTION_HOSTAPD_EVENT.equals(intent.getAction())) return;
        String mac = intent.getStringExtra("mac");
        if (mac == null || !mac.matches("(?i)([0-9a-f]{2}:){5}[0-9a-f]{2}")) return;
        mac = mac.toUpperCase(Locale.ROOT);
        boolean active = intent.getBooleanExtra("active", false);

        SharedPreferences prefs = context.getSharedPreferences("router", Context.MODE_PRIVATE);
        JSONObject history;
        try { history = new JSONObject(prefs.getString("knownClients", "{}")); }
        catch (Exception ignored) { history = new JSONObject(); }
        JSONObject client = history.optJSONObject(mac);
        if (client == null) client = new JSONObject();
        try {
            client.put("active", active);
            if (active) client.put("lastSeen", System.currentTimeMillis());
            history.put(mac, client);
            prefs.edit().putString("knownClients", history.toString()).apply();
        } catch (Exception ignored) { return; }

        Intent refresh = new Intent(ACTION_REFRESH_UI).setPackage(context.getPackageName()).putExtra("active", active);
        context.sendBroadcast(refresh);
    }
}
