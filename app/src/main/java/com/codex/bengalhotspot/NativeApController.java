package com.codex.bengalhotspot;

import java.lang.reflect.Method;
import java.lang.reflect.Proxy;
import java.util.concurrent.atomic.AtomicReference;

/** Creates/removes a Wi-Fi AP interface directly through the device HAL. */
public final class NativeApController {
    private static final String H = "com.android.wifi.x.android.hardware.wifi.V1_0.";

    public static void main(String[] args) {
        try {
            if (args.length != 1 || !(args[0].equals("create") || args[0].equals("remove"))) {
                throw new IllegalArgumentException("Expected create or remove");
            }
            if (args[0].equals("create")) System.out.println("AP_IF=" + create());
            else {
                String iface = System.getenv("BENGAL_AP_IF");
                if (iface == null || iface.isEmpty()) throw new IllegalArgumentException("BENGAL_AP_IF is missing");
                remove(iface);
                System.out.println("REMOVED=" + iface);
            }
        } catch (Throwable e) {
            e.printStackTrace(System.out);
            System.exit(1);
        }
    }

    private static String create() throws Exception {
        Class<?> wifiType = Class.forName(H + "IWifi");
        Object wifi = wifiType.getMethod("getService", String.class, boolean.class).invoke(null, "default", true);
        Object status = wifiType.getMethod("start").invoke(wifi);
        requireSuccess(status, "IWifi.start");

        AtomicReference<Object> chipIds = new AtomicReference<>();
        Class<?> idsCbType = Class.forName(H + "IWifi$getChipIdsCallback");
        Object idsCb = callback(idsCbType, (method, values) -> {
            if (values.length > 1) chipIds.set(values[1]);
        });
        wifiType.getMethod("getChipIds", idsCbType).invoke(wifi, idsCb);
        if (!(chipIds.get() instanceof Iterable)) throw new IllegalStateException("Wi-Fi HAL returned no chip IDs");

        Class<?> chipCbType = Class.forName(H + "IWifi$getChipCallback");
        Class<?> chipType = Class.forName(H + "IWifiChip");
        Class<?> apCbType = Class.forName(H + "IWifiChip$createApIfaceCallback");
        Class<?> ifaceNameCbType = Class.forName(H + "IWifiIface$getNameCallback");
        Class<?> apIfaceType = Class.forName(H + "IWifiApIface");
        for (Object id : (Iterable<?>) chipIds.get()) {
            AtomicReference<Object> chip = new AtomicReference<>();
            Object chipCb = callback(chipCbType, (method, values) -> {
                if (values.length > 1) chip.set(values[1]);
            });
            wifiType.getMethod("getChip", int.class, chipCbType).invoke(wifi, ((Number) id).intValue(), chipCb);
            if (chip.get() == null) continue;

            AtomicReference<Object> apIface = new AtomicReference<>();
            Object apCb = callback(apCbType, (method, values) -> {
                if (values.length > 1) apIface.set(values[1]);
            });
            chipType.getMethod("createApIface", apCbType).invoke(chip.get(), apCb);
            if (apIface.get() == null) continue;

            AtomicReference<Object> name = new AtomicReference<>();
            Object nameCb = callback(ifaceNameCbType, (method, values) -> {
                if (values.length > 1) name.set(values[1]);
            });
            apIfaceType.getMethod("getName", ifaceNameCbType).invoke(apIface.get(), nameCb);
            if (!(name.get() instanceof String)) throw new IllegalStateException("HAL did not return AP interface name");
            String iface = (String) name.get();
            try {
                Object binder = Class.forName("android.os.ServiceManager").getMethod("getService", String.class)
                        .invoke(null, "wifinl80211");
                if (binder == null) throw new IllegalStateException("wificond is unavailable");
                Class<?> ibinder = Class.forName("android.os.IBinder");
                Class<?> stub = Class.forName("android.net.wifi.nl80211.IWificond$Stub");
                Object wificond = stub.getMethod("asInterface", ibinder).invoke(null, binder);
                Object result = wificond.getClass().getMethod("createApInterface", String.class).invoke(wificond, iface);
                if (result == null) throw new IllegalStateException("wificond could not register " + iface);
                return iface;
            } catch (Throwable failure) {
                try { chipType.getMethod("removeApIface", String.class).invoke(chip.get(), iface); }
                catch (Throwable ignored) { }
                throw failure;
            }
        }
        throw new IllegalStateException("Wi-Fi HAL could not create an AP interface");
    }

    private static void remove(String iface) throws Exception {
        Object binder = Class.forName("android.os.ServiceManager").getMethod("getService", String.class)
                .invoke(null, "wifinl80211");
        if (binder != null) {
            Class<?> stub = Class.forName("android.net.wifi.nl80211.IWificond$Stub");
            Object service = stub.getMethod("asInterface", Class.forName("android.os.IBinder")).invoke(null, binder);
            try { service.getClass().getMethod("tearDownApInterface", String.class).invoke(service, iface); }
            catch (Throwable ignored) { }
        }
        Class<?> wifiType = Class.forName(H + "IWifi");
        Object wifi = wifiType.getMethod("getService", String.class, boolean.class).invoke(null, "default", true);
        requireSuccess(wifiType.getMethod("start").invoke(wifi), "IWifi.start");
        Class<?> idsCbType = Class.forName(H + "IWifi$getChipIdsCallback");
        AtomicReference<Object> ids = new AtomicReference<>();
        wifiType.getMethod("getChipIds", idsCbType).invoke(wifi,
                callback(idsCbType, (method, values) -> { if (values.length > 1) ids.set(values[1]); }));
        Class<?> chipCbType = Class.forName(H + "IWifi$getChipCallback");
        Class<?> chipType = Class.forName(H + "IWifiChip");
        for (Object id : (Iterable<?>) ids.get()) {
            AtomicReference<Object> chip = new AtomicReference<>();
            wifiType.getMethod("getChip", int.class, chipCbType).invoke(wifi, ((Number) id).intValue(),
                    callback(chipCbType, (method, values) -> { if (values.length > 1) chip.set(values[1]); }));
            if (chip.get() == null) continue;
            try {
                Object result = chipType.getMethod("removeApIface", String.class).invoke(chip.get(), iface);
                requireSuccess(result, "removeApIface(" + iface + ")");
                return;
            } catch (ReflectiveOperationException ignored) { }
        }
        throw new IllegalStateException("HAL could not remove AP interface " + iface);
    }

    private interface CallbackAction { void accept(String method, Object[] args); }
    private static Object callback(Class<?> type, CallbackAction action) {
        return Proxy.newProxyInstance(type.getClassLoader(), new Class<?>[]{type}, (proxy, method, args) -> {
            if (args != null) action.accept(method.getName(), args);
            return null;
        });
    }

    private static void requireSuccess(Object status, String operation) throws Exception {
        if (status == null) return;
        Object code = status.getClass().getField("code").get(status);
        if (((Number) code).intValue() != 0) throw new IllegalStateException(operation + " failed: " + status);
    }
}
