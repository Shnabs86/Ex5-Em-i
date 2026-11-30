package com.codex.bengalhotspot;

import android.app.Notification;
import android.app.NotificationChannel;
import android.app.NotificationManager;
import android.app.PendingIntent;
import android.content.Context;
import android.content.Intent;
import android.os.Build;

final class RouterNotification {
    private static final String CHANNEL_ID = "router_status_visible";
    static final int NOTIFICATION_ID = 41704;
    static final String ACTION_START = "com.codex.bengalhotspot.action.START_ROUTER";
    static final String ACTION_STOP = "com.codex.bengalhotspot.action.STOP_ROUTER";

    static void show(Context context, String text) {
        NotificationManager manager = (NotificationManager) context.getSystemService(Context.NOTIFICATION_SERVICE);
        if (manager == null) return;
        try { manager.notify(NOTIFICATION_ID, build(context, text)); } catch (SecurityException ignored) { }
    }

    static Notification build(Context context, String text) {
        NotificationManager manager = context.getSystemService(NotificationManager.class);
        if (Build.VERSION.SDK_INT >= 26) {
            NotificationChannel channel = new NotificationChannel(
                    CHANNEL_ID, "Состояние точки доступа", NotificationManager.IMPORTANCE_DEFAULT);
            channel.setDescription("Показывает, работает ли отдельная точка доступа");
            channel.setSound(null, null);
            channel.enableVibration(false);
            channel.setLockscreenVisibility(Notification.VISIBILITY_PUBLIC);
            manager.createNotificationChannel(channel);
        }
        Intent open = new Intent(context, MainActivity.class);
        PendingIntent contentIntent = PendingIntent.getActivity(context, 0, open,
                PendingIntent.FLAG_UPDATE_CURRENT | PendingIntent.FLAG_IMMUTABLE);
        Notification.Builder builder = Build.VERSION.SDK_INT >= 26
                ? new Notification.Builder(context, CHANNEL_ID)
                : new Notification.Builder(context);
        boolean running = text.contains("Точка доступа активна") || text.contains("Роутер запущен после загрузки");
        Notification.Action control = running
                ? new Notification.Action.Builder(android.R.drawable.ic_media_pause, "Остановить",
                        action(context, ACTION_STOP, 41706)).build()
                : new Notification.Action.Builder(android.R.drawable.ic_media_play, "Запустить",
                        action(context, ACTION_START, 41705)).build();
        return builder
                .setSmallIcon(R.drawable.ic_status_hotspot)
                .setContentTitle("Shnabs 4g Router")
                .setContentText(text)
                .setStyle(new Notification.BigTextStyle().bigText(text))
                .setContentIntent(contentIntent)
                .setCategory(Notification.CATEGORY_STATUS)
                .addAction(control)
                .setOnlyAlertOnce(true)
                .setOngoing(false)
                .setAutoCancel(false)
                .setShowWhen(false)
                .build();
    }

    static void cancel(Context context) {
        NotificationManager manager = (NotificationManager) context.getSystemService(Context.NOTIFICATION_SERVICE);
        if (manager != null) manager.cancel(NOTIFICATION_ID);
    }

    private static PendingIntent action(Context context, String action, int requestCode) {
        Intent intent = new Intent(context, RouterNotificationActionReceiver.class).setAction(action);
        return PendingIntent.getBroadcast(context, requestCode, intent,
                PendingIntent.FLAG_UPDATE_CURRENT | PendingIntent.FLAG_IMMUTABLE);
    }

    private RouterNotification() { }
}
