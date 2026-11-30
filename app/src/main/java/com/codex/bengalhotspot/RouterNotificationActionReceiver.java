package com.codex.bengalhotspot;

import android.content.BroadcastReceiver;
import android.content.Context;
import android.content.Intent;
import android.content.SharedPreferences;

import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

public final class RouterNotificationActionReceiver extends BroadcastReceiver {
    private static final ExecutorService WORKER = Executors.newSingleThreadExecutor();

    @Override public void onReceive(Context context, Intent intent) {
        String action = intent == null ? null : intent.getAction();
        if (!RouterNotification.ACTION_START.equals(action) && !RouterNotification.ACTION_STOP.equals(action)) return;
        Context app = context.getApplicationContext();
        PendingResult pending = goAsync();
        WORKER.execute(() -> {
            SharedPreferences prefs = app.getSharedPreferences("router", Context.MODE_PRIVATE);
            try {
                String result;
                String message;
                if (RouterNotification.ACTION_STOP.equals(action)) {
                    result = RootController.stop(app);
                    message = "Точка доступа выключена";
                } else {
                    RouterConfig config = AutoStartJobService.readConfig(prefs);
                    result = RootController.start(app, config);
                    message = "Точка доступа активна · " + config.ssid;
                }
                prefs.edit().putString("lastStatus", result).apply();
                RouterNotification.show(app, message);
            } catch (Exception e) {
                String message = "Ошибка управления точкой доступа: " + e.getMessage();
                prefs.edit().putString("lastStatus", message).apply();
                RouterNotification.show(app, message);
            } finally {
                pending.finish();
            }
        });
    }
}
