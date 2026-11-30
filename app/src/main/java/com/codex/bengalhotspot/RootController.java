package com.codex.bengalhotspot;

import android.content.Context;
import android.net.ConnectivityManager;
import android.net.LinkProperties;
import android.net.Network;
import android.net.NetworkCapabilities;
import android.telephony.TelephonyManager;

import java.io.ByteArrayOutputStream;
import java.io.InputStream;
import java.io.OutputStream;
import java.nio.charset.StandardCharsets;

final class RootController {
    private static final String STATE = "/data/local/tmp/bengal-hotspot";

    private static String internetInterface(Context context, int transport) {
        ConnectivityManager cm = context.getSystemService(ConnectivityManager.class);
        String available = null;
        for (Network network : cm.getAllNetworks()) {
            NetworkCapabilities caps = cm.getNetworkCapabilities(network);
            if (caps == null || !caps.hasTransport(transport) ||
                    !caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_NOT_VPN) ||
                    !caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET)) continue;
            LinkProperties link = cm.getLinkProperties(network);
            if (link == null || link.getRoutes().stream().noneMatch(route -> route.isDefaultRoute() &&
                    route.getDestination().getAddress() instanceof java.net.Inet4Address)) continue;
            String name = link.getInterfaceName();
            if (name == null || !name.matches("[a-zA-Z0-9_.-]{1,15}")) continue;
            if (caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_VALIDATED)) return name;
            available = name;
        }
        return available;
    }

    private static String upstreamInterface(Context context) {
        String mobile = internetInterface(context, NetworkCapabilities.TRANSPORT_CELLULAR);
        if (mobile != null && mobileDataEnabled(context)) return mobile;
        return internetInterface(context, NetworkCapabilities.TRANSPORT_WIFI);
    }

    private static boolean mobileDataEnabled(Context context) {
        TelephonyManager telephony = context.getSystemService(TelephonyManager.class);
        try {
            return telephony == null || telephony.isDataEnabled();
        } catch (UnsupportedOperationException | SecurityException ex) {
            // Some Android boxes expose a cellular network without the telephony API.
            return true;
        }
    }
    static synchronized String start(Context context, RouterConfig c) throws Exception {
        c.upstream = upstreamInterface(context);
        if (c.upstream == null) throw new IllegalStateException("Wi-Fi и мобильный интернет недоступны.");
        String subnet = c.gateway.substring(0, c.gateway.lastIndexOf('.') + 1) + "0/24";
        String script =
            "set -e\nSTATE='" + STATE + "'\nmkdir -p \"$STATE\"\n" +
            "if [ -f \"$STATE/state\" ]; then OLD_IF=$(sed -n '1p' \"$STATE/state\"); OLD_PID=$(cat \"$STATE/dnsmasq.pid\" 2>/dev/null || true); if [ -e \"/sys/class/net/$OLD_IF\" ] && [ -n \"$OLD_PID\" ] && [ \"$(cat /proc/$OLD_PID/comm 2>/dev/null)\" = dnsmasq ]; then echo 'Router already running; stop it first.'; exit 2; fi; rm -f \"$STATE/state\" \"$STATE/dnsmasq.pid\"; fi\n" +
            writeReservationFile(c) +
            "APK=$(pm path com.codex.bengalhotspot | sed -n 's/^package://p' | head -n 1)\n" +
            "if [ -z \"$APK\" ]; then echo 'Cannot locate the installed app APK.'; exit 3; fi\n" +
            "export CLASSPATH=\"$APK:/apex/com.android.wifi/javalib/service-wifi.jar\"\n" +
            "AP_IF=''\nif [ -f \"$STATE/interface\" ]; then AP_IF=$(cat \"$STATE/interface\"); fi\n" +
            "if [ -z \"$AP_IF\" ] || [ ! -e \"/sys/class/net/$AP_IF\" ]; then AP_IF=$(app_process /system/bin com.codex.bengalhotspot.NativeApController create | sed -n 's/^AP_IF=//p' | tail -n 1); fi\n" +
            "if [ -z \"$AP_IF\" ] || [ ! -e \"/sys/class/net/$AP_IF\" ]; then echo 'Wi-Fi HAL did not create a persistent AP interface.'; exit 4; fi\n" +
            "printf '%s\\n' \"$AP_IF\" > \"$STATE/interface\"\n" +
            "HOSTAPD_CONF=/data/vendor/wifi/hostapd/bengal-custom.conf\n" +
            "printf '%s\\n' \"interface=$AP_IF\" 'driver=nl80211' " + q("ssid=" + c.ssid) + " 'hw_mode=g' 'channel=6' 'ieee80211n=1' 'wpa=2' 'wpa_key_mgmt=WPA-PSK' 'rsn_pairwise=CCMP' " + q("wpa_passphrase=" + c.password) + " 'ctrl_interface=/data/vendor/wifi/hostapd/ctrl' | su wifi -c 'cat > /data/vendor/wifi/hostapd/bengal-custom.conf'\n" +
            "su wifi -c 'chmod 600 /data/vendor/wifi/hostapd/bengal-custom.conf; restorecon /data/vendor/wifi/hostapd/bengal-custom.conf 2>/dev/null || true'\nsetprop ctl.start hostapd\n" +
            "i=0; while [ $i -lt 10 ] && ! su wifi -c '/vendor/bin/hostapd_cli -p/data/vendor/wifi/hostapd -iglobal ping' 2>/dev/null | grep -q PONG; do i=$((i + 1)); sleep 1; done\n" +
            "HOSTAPD_RESULT=$(su wifi -c \"/vendor/bin/hostapd_cli -p/data/vendor/wifi/hostapd -iglobal raw 'ADD $AP_IF config=$HOSTAPD_CONF'\")\necho \"hostapd: $HOSTAPD_RESULT\"\n" +
            "if [ \"$HOSTAPD_RESULT\" != OK ]; then echo 'hostapd rejected the standalone interface.'; exit 5; fi\n" +
            "HOSTAPD_ENABLE=$(su wifi -c \"/vendor/bin/hostapd_cli -p/data/vendor/wifi/hostapd/ctrl -i$AP_IF enable\")\necho \"hostapd enable: $HOSTAPD_ENABLE\"\n" +
            "if [ \"$HOSTAPD_ENABLE\" != OK ]; then echo 'hostapd could not enable the AP BSS.'; exit 5; fi\n" +
            "HOSTAPD_STATUS=$(su wifi -c \"/vendor/bin/hostapd_cli -p/data/vendor/wifi/hostapd/ctrl -i$AP_IF status\")\necho \"$HOSTAPD_STATUS\"\necho \"$HOSTAPD_STATUS\" | grep -q '^state=ENABLED' || { echo 'hostapd BSS did not reach ENABLED state.'; exit 5; }\n" +
            "i=0; while [ $i -lt 10 ] && [ ! -e \"/sys/class/net/$AP_IF\" ]; do i=$((i + 1)); sleep 1; done\n" +
            "if [ ! -e \"/sys/class/net/$AP_IF\" ]; then echo 'hostapd did not keep the HAL AP interface.'; exit 5; fi\n" +
            "if ss -ulpn 2>/dev/null | grep -E '(:|\\])67[[:space:]]' >/dev/null; then echo 'UDP/67 is already occupied; refusing to start a second DHCP server.'; exit 6; fi\n" +
            "OLD_FORWARD=$(cat /proc/sys/net/ipv4/ip_forward)\n" +
            "printf '%s\\n' \"$AP_IF\" " + q(c.upstream) + " " + q(subnet) + " " + q(c.gateway) + " \"$OLD_FORWARD\" > \"$STATE/state\"\n" +
            "ip link set \"$AP_IF\" up\nip addr replace " + q(c.gateway + "/24") + " dev \"$AP_IF\"\n" +
            "ip rule del priority 8990 to " + q(subnet) + " lookup main 2>/dev/null || true\n" +
            "ip rule add priority 8990 to " + q(subnet) + " lookup main\n" +
            "ip rule del priority 9000 from " + q(subnet) + " lookup " + q(c.upstream) + " 2>/dev/null || true\n" +
            "ip rule add priority 9000 from " + q(subnet) + " lookup " + q(c.upstream) + "\n" +
            "echo 1 > /proc/sys/net/ipv4/ip_forward\n" +
            "iptables -C INPUT -i \"$AP_IF\" -p udp --dport 67 -j ACCEPT 2>/dev/null || iptables -I INPUT 1 -i \"$AP_IF\" -p udp --dport 67 -j ACCEPT\n" +
            "iptables -C INPUT -i \"$AP_IF\" -p udp --dport 53 -j ACCEPT 2>/dev/null || iptables -I INPUT 1 -i \"$AP_IF\" -p udp --dport 53 -j ACCEPT\n" +
            "iptables -C INPUT -i \"$AP_IF\" -p tcp --dport 53 -j ACCEPT 2>/dev/null || iptables -I INPUT 1 -i \"$AP_IF\" -p tcp --dport 53 -j ACCEPT\n" +
            "iptables -C FORWARD -i \"$AP_IF\" -o " + q(c.upstream) + " -s " + q(subnet) + " -j ACCEPT 2>/dev/null || iptables -I FORWARD 1 -i \"$AP_IF\" -o " + q(c.upstream) + " -s " + q(subnet) + " -j ACCEPT\n" +
            "iptables -C FORWARD -i " + q(c.upstream) + " -o \"$AP_IF\" -d " + q(subnet) + " -m conntrack --ctstate RELATED,ESTABLISHED -j ACCEPT 2>/dev/null || iptables -I FORWARD 1 -i " + q(c.upstream) + " -o \"$AP_IF\" -d " + q(subnet) + " -m conntrack --ctstate RELATED,ESTABLISHED -j ACCEPT\n" +
            "iptables -t nat -C POSTROUTING -s " + q(subnet) + " -o " + q(c.upstream) + " -j MASQUERADE 2>/dev/null || iptables -t nat -I POSTROUTING 1 -s " + q(subnet) + " -o " + q(c.upstream) + " -j MASQUERADE\n" +
            "/system/bin/dnsmasq --interface=\"$AP_IF\" --listen-address=" + q(c.gateway) +
            " --bind-interfaces --dhcp-broadcast --dhcp-authoritative --no-resolv --server=" + q("1.1.1.1@" + c.upstream) + " --server=" + q("8.8.8.8@" + c.upstream) +
            dhcpRangeArgs(c) +
            " --dhcp-option=3," + q(c.gateway) + " --dhcp-option=6," + q(c.gateway) +
            " --dhcp-hostsfile=\"$STATE/hosts\" --dhcp-leasefile=\"$STATE/leases\" --pid-file=\"$STATE/dnsmasq.pid\" --user=root >/dev/null 2>&1 </dev/null\n" +
            "app_process /system/bin com.codex.bengalhotspot.RootStatusIconController show >/dev/null 2>&1 || true\n" +
            clientMonitorSetupScript() +
            "echo \"Started standalone AP on $AP_IF via " + c.upstream + " (custom hostapd + dnsmasq).\"\n";
        String result = root(script);
        RouteMonitorService.watch(context);
        return result;
    }

    private static String writeReservationFile(RouterConfig config) {
        StringBuilder hosts = new StringBuilder();
        for (RouterConfig.Reservation r : config.reservations) {
            if (!r.mac.matches("(?i)([0-9a-f]{2}:){5}[0-9a-f]{2}") ||
                    !r.ip.matches("([0-9]{1,3}\\.){3}[0-9]{1,3}") ||
                    !r.hostname.matches("[A-Za-z0-9-]{1,63}")) {
                throw new IllegalArgumentException("Некорректная резервация DHCP.");
            }
            hosts.append(r.mac).append(",id:*,").append(r.ip)
                    .append(',').append(r.hostname).append(",infinite\n");
        }
        return "umask 077\nprintf '%s' " + q(hosts.toString()) + " > \"$STATE/hosts.new\"\n" +
                "mv -f \"$STATE/hosts.new\" \"$STATE/hosts\"\numask 022\n";
    }

    static synchronized void reloadReservations(RouterConfig config) throws Exception {
        root("set -e\nSTATE=" + q(STATE) + "\n" +
                "[ -s \"$STATE/state\" ] || exit 0\n" +
                "GW=$(sed -n '4p' \"$STATE/state\")\n" +
                "[ \"$GW\" = " + q(config.gateway) + " ] || { echo 'Сначала примените новый адрес шлюза'; exit 1; }\n" +
                "PID=$(cat \"$STATE/dnsmasq.pid\" 2>/dev/null || true)\n" +
                "case \"$PID\" in ''|*[!0-9]*) echo 'DHCP не запущен'; exit 1 ;; esac\n" +
                "tr '\\0' '\\n' < \"/proc/$PID/cmdline\" | grep -Fxq -- \"--pid-file=$STATE/dnsmasq.pid\" || exit 1\n" +
                writeReservationFile(config) +
                "kill -HUP \"$PID\"\n");
    }

    private static String dhcpRangeArgs(RouterConfig config) {
        return " --dhcp-range=" + q(config.dhcpStart + "," + config.dhcpEnd + ",255.255.255.0,12h");
    }

    static synchronized String refreshRoute(Context context) throws Exception {
        String iface = upstreamInterface(context);
        try (InputStream in = context.getAssets().open("refresh-route.sh")) {
            java.io.BufferedReader reader = new java.io.BufferedReader(new java.io.InputStreamReader(in, StandardCharsets.UTF_8));
            StringBuilder body = new StringBuilder();
            String line;
            while ((line = reader.readLine()) != null) body.append(line).append('\n');
            return root("NEXT=" + q(iface == null ? "" : iface) + "\n" + body);
        }
    }

    static synchronized String stop(Context context) throws Exception {
        String script =
            "STATE='" + STATE + "'\n" +
            "if [ -f \"$STATE/hostapd-client.pid\" ]; then kill $(cat \"$STATE/hostapd-client.pid\") 2>/dev/null || true; rm -f \"$STATE/hostapd-client.pid\"; fi\n" +
            // User expects Stop to also clean up a system Soft AP enabled externally.
            "cmd wifi stop-softap >/dev/null 2>&1 || true\n" +
            "if [ ! -f \"$STATE/state\" ]; then\n" +
            " if [ -f \"$STATE/interface\" ]; then AP_IF=$(cat \"$STATE/interface\"); su wifi -c \"/vendor/bin/hostapd_cli -p/data/vendor/wifi/hostapd -iglobal raw 'REMOVE $AP_IF'\" >/dev/null 2>&1 || true; APK=$(pm path com.codex.bengalhotspot | sed -n 's/^package://p' | head -n 1); export CLASSPATH=\"$APK:/apex/com.android.wifi/javalib/service-wifi.jar\"; app_process /system/bin com.codex.bengalhotspot.RootStatusIconController hide >/dev/null 2>&1 || true; export BENGAL_AP_IF=\"$AP_IF\"; app_process /system/bin com.codex.bengalhotspot.NativeApController remove >/dev/null 2>&1 || true; fi\n" +
            " su wifi -c 'rm -f /data/vendor/wifi/hostapd/bengal-custom.conf' 2>/dev/null || true; rm -rf \"$STATE\"; echo 'Standalone AP cleanup requested.'; exit 0; fi\n" +
            "AP_IF=$(sed -n '1p' \"$STATE/state\"); UP=$(sed -n '2p' \"$STATE/state\"); SUBNET=$(sed -n '3p' \"$STATE/state\"); GW=$(sed -n '4p' \"$STATE/state\"); OLD_FORWARD=$(sed -n '5p' \"$STATE/state\")\n" +
            "[ -f \"$STATE/dnsmasq.pid\" ] && kill $(cat \"$STATE/dnsmasq.pid\") 2>/dev/null || true\n" +
            "iptables -D INPUT -i \"$AP_IF\" -p udp --dport 67 -j ACCEPT 2>/dev/null || true\n" +
            "iptables -D INPUT -i \"$AP_IF\" -p udp --dport 53 -j ACCEPT 2>/dev/null || true\n" +
            "iptables -D INPUT -i \"$AP_IF\" -p tcp --dport 53 -j ACCEPT 2>/dev/null || true\n" +
            "iptables -D FORWARD -i \"$AP_IF\" -o \"$UP\" -s \"$SUBNET\" -j ACCEPT 2>/dev/null || true\n" +
            "iptables -D FORWARD -i \"$UP\" -o \"$AP_IF\" -d \"$SUBNET\" -m conntrack --ctstate RELATED,ESTABLISHED -j ACCEPT 2>/dev/null || true\n" +
            "iptables -t nat -D POSTROUTING -s \"$SUBNET\" -o \"$UP\" -j MASQUERADE 2>/dev/null || true\n" +
            "ip rule del priority 8990 to \"$SUBNET\" lookup main 2>/dev/null || true\n" +
            "ip rule del priority 9000 from \"$SUBNET\" lookup \"$UP\" 2>/dev/null || true\n" +
            "ip rule del priority 9001 from \"$SUBNET\" unreachable 2>/dev/null || true\n" +
            "ip addr del \"$GW/24\" dev \"$AP_IF\" 2>/dev/null || true\n" +
            "echo \"$OLD_FORWARD\" > /proc/sys/net/ipv4/ip_forward 2>/dev/null || true\n" +
            "APK=$(pm path com.codex.bengalhotspot | sed -n 's/^package://p' | head -n 1); export CLASSPATH=\"$APK:/apex/com.android.wifi/javalib/service-wifi.jar\"; app_process /system/bin com.codex.bengalhotspot.RootStatusIconController hide >/dev/null 2>&1 || true\n" +
            "HOSTAPD_CONF=/data/vendor/wifi/hostapd/bengal-custom.conf\n" +
            "su wifi -c \"/vendor/bin/hostapd_cli -p/data/vendor/wifi/hostapd -iglobal raw 'REMOVE $AP_IF'\" >/dev/null 2>&1 || true\n" +
            "APK=$(pm path com.codex.bengalhotspot | sed -n 's/^package://p' | head -n 1); export CLASSPATH=\"$APK:/apex/com.android.wifi/javalib/service-wifi.jar\"; export BENGAL_AP_IF=\"$AP_IF\"; app_process /system/bin com.codex.bengalhotspot.NativeApController remove >/dev/null 2>&1 || true\n" +
            "su wifi -c 'rm -f /data/vendor/wifi/hostapd/bengal-custom.conf' 2>/dev/null || true\n" +
            "rm -rf \"$STATE\"\necho 'Router and system Soft AP stop requested.'\n";
        String result = root(script);
        context.stopService(new android.content.Intent(context, RouteMonitorService.class));
        return result;
    }

    static String readClients() throws Exception {
        String script =
            "STATE='" + STATE + "'\n" +
            "AP_IF=''\n" +
            "if [ -f \"$STATE/state\" ]; then AP_IF=$(sed -n '1p' \"$STATE/state\"); fi\n" +
            "if [ -z \"$AP_IF\" ]; then AP_IF=$(dumpsys wifi | awk '/Dump of SoftApManager/ { block=1; started=0 } block && /current StateMachine mode: StartedState/ { started=1 } block && /mApInterfaceName:/ { iface=$NF; if (started && iface != \"null\") { print iface; exit } } /Dump of ActiveModeWarden/ { block=0 }'); fi\n" +
            "if [ -z \"$AP_IF\" ] || [ ! -e \"/sys/class/net/$AP_IF\" ]; then echo AP_STOPPED; exit 0; fi\n" +
            "if ! ip -o link show dev \"$AP_IF\" 2>/dev/null | grep -q '<[^>]*UP'; then echo AP_STOPPED; exit 0; fi\n" +
            "echo AP_ACTIVE\n" +
            "echo AP_IF=$AP_IF\n" +
            "echo STATIONS\n" +
            "if command -v iw >/dev/null 2>&1; then iw dev \"$AP_IF\" station dump 2>/dev/null || true; fi\n" +
            "if su wifi -c \"/vendor/bin/hostapd_cli -p/data/vendor/wifi/hostapd/ctrl -i$AP_IF ping\" 2>/dev/null | grep -q PONG; then echo STATIONS_READY; su wifi -c \"/vendor/bin/hostapd_cli -p/data/vendor/wifi/hostapd/ctrl -i$AP_IF all_sta\" 2>/dev/null | awk '{ mac=$1; if (mac == \"STA\" || mac == \"Station\") mac=$2; if (length(mac) == 17 && gsub(/:/, \":\", mac) == 5 && mac ~ /^[[:xdigit:]:]+$/) print \"Station \" toupper(mac) }'; fi\n" +
            "echo TETHERING\n" +
            "dumpsys tethering | grep 'client: /' || true\n" +
            "echo NEIGHBORS\n" +
            "ip neigh show dev \"$AP_IF\" 2>/dev/null || true\n" +
            "echo LEASES\n" +
            "[ -f \"$STATE/leases\" ] && cat \"$STATE/leases\" || true\n";
        return root(script);
    }

    static String ensureClientMonitor() throws Exception {
        return root("STATE='" + STATE + "'\n" +
                "if [ ! -f \"$STATE/state\" ]; then echo 'Standalone AP is not running.'; exit 0; fi\n" +
                "AP_IF=$(sed -n '1p' \"$STATE/state\")\n" +
                clientMonitorSetupScript());
    }

    private static String clientMonitorSetupScript() {
        return "PID_FILE=\"$STATE/hostapd-client.pid\"\n" +
                // Always replace the monitor so an app update cannot leave an old action script running.
                "if [ -f \"$PID_FILE\" ]; then kill $(cat \"$PID_FILE\") 2>/dev/null || true; rm -f \"$PID_FILE\"; fi\n" +
                "cat > \"$STATE/client-event.sh\" <<'SHANBS_CLIENT_EVENT'\n" +
                "#!/system/bin/sh\n" +
                // hostapd_cli passes the interface and full event string as a single argument on some builds.
                "set -f\n" +
                "EVENT_ARGS=\"$*\"\n" +
                "set -- $EVENT_ARGS\n" +
                "case \"$2\" in AP-STA-CONNECTED) ACTIVE=true ;; AP-STA-DISCONNECTED) ACTIVE=false ;; *) exit 0 ;; esac\n" +
                "MAC=\"$3\"\n" +
                "case \"$MAC\" in [[:xdigit:]][[:xdigit:]]:[[:xdigit:]][[:xdigit:]]:[[:xdigit:]][[:xdigit:]]:[[:xdigit:]][[:xdigit:]]:[[:xdigit:]][[:xdigit:]]:[[:xdigit:]][[:xdigit:]]) ;; *) exit 0 ;; esac\n" +
                "echo \"$(date +%s) $2 $MAC $ACTIVE\" >> \"$STATE/client-events.log\"\n" +
                "/system/bin/am broadcast --user 0 -a com.codex.bengalhotspot.CLIENT_STATE_CHANGED -n com.codex.bengalhotspot/.ClientStateReceiver --es mac \"$MAC\" --ez active \"$ACTIVE\" >> \"$STATE/client-events.log\" 2>&1\n" +
                "SHANBS_CLIENT_EVENT\n" +
                "chmod 755 \"$STATE/client-event.sh\"\n" +
                "touch \"$STATE/client-events.log\"; chmod 666 \"$STATE/client-events.log\"\n" +
                "su wifi -c \"/vendor/bin/hostapd_cli -B -p/data/vendor/wifi/hostapd/ctrl -i$AP_IF -a$STATE/client-event.sh -P$PID_FILE\" >/dev/null 2>&1 || true\n" +
                "sleep 1\n" +
                "if [ -f \"$PID_FILE\" ] && kill -0 $(cat \"$PID_FILE\") 2>/dev/null; then echo 'Client connect/disconnect events enabled.'; else echo 'Warning: hostapd event monitor did not start.'; fi\n";
    }

    static String readQuickSettingsTiles() throws Exception {
        return root("settings get secure sysui_qs_tiles");
    }

    private static String root(String script) throws Exception {
        Process p = new ProcessBuilder("su").redirectErrorStream(true).start();
        try (OutputStream in = p.getOutputStream()) {
            in.write("[ \"$(id -u)\" = 0 ] || { echo 'Предоставьте приложению root-доступ в Magisk'; exit 1; }\n".getBytes(StandardCharsets.UTF_8));
            in.write(script.getBytes(StandardCharsets.UTF_8));
            in.write("exit\n".getBytes(StandardCharsets.UTF_8));
        }
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        try (InputStream stream = p.getInputStream()) {
            byte[] buffer = new byte[4096];
            int n;
            while ((n = stream.read(buffer)) != -1) out.write(buffer, 0, n);
        }
        int exit = p.waitFor();
        String text = new String(out.toByteArray(), StandardCharsets.UTF_8).trim();
        if (exit != 0) throw new IllegalStateException(text.isEmpty() ? "Root command failed: " + exit : text);
        return text.isEmpty() ? "Done." : text;
    }

    private static String q(String s) { return "'" + s.replace("'", "'\\''") + "'"; }
}
