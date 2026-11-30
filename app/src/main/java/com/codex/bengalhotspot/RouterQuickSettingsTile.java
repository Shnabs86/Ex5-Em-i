package com.codex.bengalhotspot;

import android.content.Context;
import android.content.SharedPreferences;
import android.graphics.drawable.Icon;
import android.os.Handler;
import android.os.Looper;
import android.service.quicksettings.Tile;
import android.service.quicksettings.TileService;
import android.util.Log;

import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

public final class RouterQuickSettingsTile extends TileService {
    private static final String TAG = "ShnabsTile";
    private static final ExecutorService WORKER = Executors.newSingleThreadExecutor();
    private final Handler main = new Handler(Looper.getMainLooper());

    @Override public void onTileAdded() {
        super.onTileAdded();
        Log.i(TAG, "onTileAdded");
    }

    @Override public void onTileRemoved() {
        super.onTileRemoved();
        Log.i(TAG, "onTileRemoved");
    }

    @Override public void onStartListening() {
        super.onStartListening();
        Log.i(TAG, "onStartListening");
        refreshTile();
    }

    @Override public void onClick() {
        super.onClick();
        Log.i(TAG, "onClick");
        Tile tile = getQsTile();
        if (tile != null) {
            tile.setSubtitle("Переключение…");
            tile.updateTile();
        }
        WORKER.execute(() -> {
            Context app = getApplicationContext();
            SharedPreferences prefs = app.getSharedPreferences("router", MODE_PRIVATE);
            try {
                boolean running = RootController.readClients().contains("AP_ACTIVE");
                Log.i(TAG, "AP state before click: " + (running ? "active" : "inactive"));
                String result;
                String message;
                if (running) {
                    result = RootController.stop(app);
                    message = "Точка доступа выключена";
                } else {
                    RouterConfig config = AutoStartJobService.readConfig(prefs);
                    result = RootController.start(app, config);
                    message = "Точка доступа активна · " + config.ssid;
                }
                prefs.edit().putString("lastStatus", result).apply();
                Log.i(TAG, "Toggle completed: " + result.replace('\n', ' '));
                RouterNotification.show(app, message);
            } catch (Exception e) {
                String message = "Ошибка управления точкой доступа: " + e.getMessage();
                prefs.edit().putString("lastStatus", message).apply();
                Log.e(TAG, message, e);
                RouterNotification.show(app, message);
            }
            main.post(this::refreshTile);
        });
    }

    private void refreshTile() {
        Tile tile = getQsTile();
        if (tile == null) return;
        tile.setIcon(Icon.createWithResource(this, R.drawable.ic_status_hotspot));
        tile.setLabel("Shnabs 4g Router");
        tile.setState(Tile.STATE_INACTIVE);
        tile.setSubtitle("Проверка…");
        tile.updateTile();
        WORKER.execute(() -> {
            boolean running = false;
            try { running = RootController.readClients().contains("AP_ACTIVE"); }
            catch (Exception e) { Log.e(TAG, "Could not refresh AP state", e); }
            final boolean active = running;
            main.post(() -> {
                Tile current = getQsTile();
                if (current == null) return;
                current.setIcon(Icon.createWithResource(this, R.drawable.ic_status_hotspot));
                current.setLabel("Shnabs 4g Router");
                current.setSubtitle(active ? "Запущена" : "Остановлена");
                current.setState(active ? Tile.STATE_ACTIVE : Tile.STATE_INACTIVE);
                current.updateTile();
            });
        });
    }
}
