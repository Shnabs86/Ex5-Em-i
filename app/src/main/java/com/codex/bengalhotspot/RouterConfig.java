package com.codex.bengalhotspot;

import java.util.ArrayList;
import java.util.List;

final class RouterConfig {
    String ssid, password, gateway, dhcpStart, dhcpEnd, upstream;
    final List<Reservation> reservations = new ArrayList<>();

    static final class Reservation {
        final String mac, ip, hostname;
        Reservation(String mac, String ip, String hostname) {
            this.mac = mac; this.ip = ip; this.hostname = hostname;
        }
    }
}
