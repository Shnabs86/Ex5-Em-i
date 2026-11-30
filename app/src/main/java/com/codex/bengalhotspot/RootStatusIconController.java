package com.codex.bengalhotspot;

import android.os.IBinder;

import java.lang.reflect.Method;

/** Updates the SystemUI hotspot slot from the rooted AP controller. */
public final class RootStatusIconController {
    private static final String PACKAGE = "com.codex.bengalhotspot";
    private static final String SLOT = "hotspot";

    public static void main(String[] args) {
        try {
            if (args.length == 0 || "show".equals(args[0])) show();
            else hide();
        } catch (Throwable error) {
            System.err.println("Status-bar AP icon update failed: " + error);
            error.printStackTrace(System.err);
        }
    }

    private static Object service() throws Exception {
        Class<?> manager = Class.forName("android.os.ServiceManager");
        Method getService = manager.getDeclaredMethod("getService", String.class);
        getService.setAccessible(true);
        IBinder binder = (IBinder) getService.invoke(null, "statusbar");
        if (binder == null) throw new IllegalStateException("statusbar service unavailable");
        Class<?> stub = Class.forName("com.android.internal.statusbar.IStatusBarService$Stub");
        Method asInterface = stub.getDeclaredMethod("asInterface", IBinder.class);
        asInterface.setAccessible(true);
        return asInterface.invoke(null, binder);
    }

    private static void show() throws Exception {
        Object statusBar = service();
        Class<?> api = Class.forName("com.android.internal.statusbar.IStatusBarService");
        Method setIcon = api.getMethod("setIcon", String.class, String.class, int.class, int.class, String.class);
        setIcon.invoke(statusBar, SLOT, PACKAGE, R.drawable.ic_status_hotspot, 0, "Shnabs 4g Router active");
        Method setVisible = api.getMethod("setIconVisibility", String.class, boolean.class);
        setVisible.invoke(statusBar, SLOT, true);
    }

    private static void hide() throws Exception {
        Object statusBar = service();
        Class<?> api = Class.forName("com.android.internal.statusbar.IStatusBarService");
        Method removeIcon = api.getMethod("removeIcon", String.class);
        removeIcon.invoke(statusBar, SLOT);
    }

    private RootStatusIconController() { }
}
