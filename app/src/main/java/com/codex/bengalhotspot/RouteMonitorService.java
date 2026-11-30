package com.codex.bengalhotspot;

import android.app.Service;
import android.content.Context;
import android.content.Intent;
import android.net.*;
import android.os.Handler;
import android.os.HandlerThread;
import android.os.IBinder;
import android.util.Log;

public final class RouteMonitorService extends Service {
    private ConnectivityManager cm;
    private HandlerThread thread;
    private Handler handler;
    private volatile boolean closing;
    private long retry;
    private String last = "";
    private final Runnable check = this::reconcile;
    private final ConnectivityManager.NetworkCallback internetNetworks = callback();
    private final ConnectivityManager.NetworkCallback systemDefault = callback();

    static void watch(Context context) {
        context.startForegroundService(new Intent(context, RouteMonitorService.class));
    }

    private ConnectivityManager.NetworkCallback callback() {
        return new ConnectivityManager.NetworkCallback() {
            @Override public void onAvailable(Network n) { changed(); }
            @Override public void onLost(Network n) { changed(); }
            @Override public void onLinkPropertiesChanged(Network n, LinkProperties p) { changed(); }
            @Override public void onCapabilitiesChanged(Network n, NetworkCapabilities c) { changed(); }
        };
    }

    private void changed() {
        if (closing) return;
        retry = 2000;
        handler.removeCallbacks(check);
        handler.postDelayed(check, 400);
    }

    private void reconcile() {
        if (closing) return;
        String result;
        try {
            result = RootController.refreshRoute(this);
        } catch (Exception ex) {
            result = "ERROR " + ex.getMessage();
        }
        if (closing) return;
        if (result.equals("STOPPED")) { stopSelf(); return; }
        if (!result.equals(last)) {
            last = result;
            Log.i("ShnabsRoute", result);
            String status = result.startsWith("OK ") ? "Точка доступа активна · интернет через " + result.substring(3)
                    : result.equals("WAITING") ? "Точка доступа активна · ожидаю Wi-Fi или мобильную сеть"
                    : "Точка доступа активна · проверяю маршрут интернета";
            RouterNotification.show(this, status);
        }
        if (!result.startsWith("OK ")) {
            handler.removeCallbacks(check);
            handler.postDelayed(check, retry);
            retry = Math.min(60000, retry * 2);
        }
    }

    @Override public void onCreate() {
        super.onCreate();
        startForeground(RouterNotification.NOTIFICATION_ID, RouterNotification.build(this, "Точка доступа активна · проверяю 4G"));
        cm = getSystemService(ConnectivityManager.class);
        thread = new HandlerThread("ShnabsRoute");
        thread.start();
        handler = new Handler(thread.getLooper());
        cm.registerNetworkCallback(new NetworkRequest.Builder().clearCapabilities()
                .addCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET).build(), internetNetworks, handler);
        cm.registerDefaultNetworkCallback(systemDefault, handler);
    }

    @Override public int onStartCommand(Intent intent, int flags, int id) {
        handler.post(this::changed);
        return START_STICKY;
    }

    @Override public void onDestroy() {
        closing = true;
        cm.unregisterNetworkCallback(internetNetworks);
        cm.unregisterNetworkCallback(systemDefault);
        handler.removeCallbacksAndMessages(null);
        thread.quitSafely();
        super.onDestroy();
    }

    @Override public IBinder onBind(Intent intent) { return null; }
}
