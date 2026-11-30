package com.codex.bengalhotspot;

import android.content.BroadcastReceiver;
import android.content.Context;
import android.content.Intent;

public final class AutostartReceiver extends BroadcastReceiver {
    @Override public void onReceive(Context context, Intent intent) {
        if (Intent.ACTION_BOOT_COMPLETED.equals(intent.getAction()) &&
                context.getSharedPreferences("router", Context.MODE_PRIVATE).getBoolean("autoStart", false))
            AutoStartJobService.schedule(context);
    }
}
