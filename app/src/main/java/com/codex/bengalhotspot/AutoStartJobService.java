package com.codex.bengalhotspot;

import android.app.job.JobInfo;
import android.app.job.JobParameters;
import android.app.job.JobScheduler;
import android.app.job.JobService;
import android.content.ComponentName;
import android.content.Context;
import android.content.SharedPreferences;

import org.json.JSONArray;
import org.json.JSONObject;

import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

public final class AutoStartJobService extends JobService {
    private static final int JOB_ID = 41703;
    private final ExecutorService worker = Executors.newSingleThreadExecutor();

    static void schedule(Context context) {
        JobScheduler scheduler = (JobScheduler) context.getSystemService(Context.JOB_SCHEDULER_SERVICE);
        JobInfo job = new JobInfo.Builder(JOB_ID, new ComponentName(context, AutoStartJobService.class))
                .setPersisted(true)
                .setMinimumLatency(5000)
                .setOverrideDeadline(30000)
                .build();
        scheduler.schedule(job);
    }

    static void cancel(Context context) {
        JobScheduler scheduler = (JobScheduler) context.getSystemService(Context.JOB_SCHEDULER_SERVICE);
        scheduler.cancel(JOB_ID);
    }

    @Override public boolean onStartJob(JobParameters params) {
        SharedPreferences prefs = getSharedPreferences("router", MODE_PRIVATE);
        if (!prefs.getBoolean("autoStart", false)) return false;
        final RouterConfig config;
        try {
            config = readConfig(prefs);
        } catch (Exception e) {
            prefs.edit().putString("lastStatus", "Автозапуск: ошибка конфигурации — " + e.getMessage()).apply();
            return false;
        }
        worker.execute(() -> {
            try {
                Thread.sleep(5000);
                RootController.stop(this);
                String result = RootController.start(this, config);
                prefs.edit().putString("lastStatus", "Автозапуск: " + result).apply();
                RouterNotification.show(getApplicationContext(), "Роутер запущен после загрузки · " + config.ssid);
            } catch (Exception e) {
                String message = "Автозапуск не выполнен: " + e.getMessage();
                prefs.edit().putString("lastStatus", message).apply();
                RouterNotification.show(getApplicationContext(), message);
            }
            jobFinished(params, false);
        });
        return true;
    }

    @Override public boolean onStopJob(JobParameters params) {
        return getSharedPreferences("router", MODE_PRIVATE).getBoolean("autoStart", false);
    }

    @Override public void onDestroy() {
        worker.shutdown();
        super.onDestroy();
    }

    static RouterConfig readConfig(SharedPreferences prefs) throws Exception {
        RouterConfig c = new RouterConfig();
        c.ssid = prefs.getString("ssid", "");
        c.password = prefs.getString("password", "");
        c.gateway = prefs.getString("gateway", "");
        c.dhcpStart = prefs.getString("first", "");
        c.dhcpEnd = prefs.getString("last", "");
        if (c.ssid.isEmpty() || c.password.length() < 8 || c.gateway.isEmpty() ||
                c.dhcpStart.isEmpty() || c.dhcpEnd.isEmpty()) {
            throw new IllegalStateException("сохраните корректные настройки в приложении");
        }
        JSONArray saved = new JSONArray(prefs.getString("reservations", "[]"));
        for (int i=0; i<saved.length(); i++) {
            JSONObject row = saved.getJSONObject(i);
            c.reservations.add(new RouterConfig.Reservation(
                    row.getString("mac"), row.getString("ip"), row.getString("hostname")));
        }
        return c;
    }
}
