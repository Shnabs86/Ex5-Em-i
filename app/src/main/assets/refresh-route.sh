#!/system/bin/sh
set -eu
STATE=/data/local/tmp/bengal-hotspot
[ -s "$STATE/state" ] || { echo STOPPED; exit 0; }
AP=$(sed -n '1p' "$STATE/state")
OLD=$(sed -n '2p' "$STATE/state")
NET=$(sed -n '3p' "$STATE/state")
GW=$(sed -n '4p' "$STATE/state")
[ -e "/sys/class/net/$AP" ] || { echo STOPPED; exit 0; }

# A lookup without a usable default otherwise continues to Android's Wi-Fi/VPN rules.
rules=$(ip -4 rule show)
has_rule() { printf '%s\n' "$rules" | awk -v p="$1:" -v side="$2" -v dest="$3" -v tail="$4" '$1==p && $NF==tail {for(i=2;i<NF;i++) if($i==side && $(i+1)==dest) found=1} END{exit !found}'; }
has_rule 9001 from "$NET" unreachable || ip -4 rule add priority 9001 from "$NET" unreachable
has_rule 8990 to "$NET" main || ip -4 rule add priority 8990 to "$NET" lookup main
if [ -z "$NEXT" ] || ! ip -4 route show table "$NEXT" 2>/dev/null | grep -q "^default .*dev $NEXT "; then
    ip -4 rule del priority 9000 from "$NET" lookup "$OLD" 2>/dev/null || true
    echo WAITING
    exit 0
fi
ensure() { table=$1; shift; chain=$1; shift; iptables -w -t "$table" -C "$chain" "$@" 2>/dev/null || iptables -w -t "$table" -I "$chain" 1 "$@"; }
ensure filter FORWARD -i "$AP" -o "$NEXT" -s "$NET" -j ACCEPT
ensure filter FORWARD -i "$NEXT" -o "$AP" -d "$NET" -m conntrack --ctstate RELATED,ESTABLISHED -j ACCEPT
ensure nat POSTROUTING -s "$NET" -o "$NEXT" -j MASQUERADE
has_rule 9000 from "$NET" "$NEXT" || ip -4 rule add priority 9000 from "$NET" lookup "$NEXT"
if [ "$NEXT" != "$OLD" ]; then
    ip -4 rule del priority 9000 from "$NET" lookup "$OLD" 2>/dev/null || true
    iptables -w -D FORWARD -i "$AP" -o "$OLD" -s "$NET" -j ACCEPT 2>/dev/null || true
    iptables -w -D FORWARD -i "$OLD" -o "$AP" -d "$NET" -m conntrack --ctstate RELATED,ESTABLISHED -j ACCEPT 2>/dev/null || true
    iptables -w -t nat -D POSTROUTING -s "$NET" -o "$OLD" -j MASQUERADE 2>/dev/null || true
    { printf '%s\n' "$AP" "$NEXT"; tail -n +3 "$STATE/state"; } > "$STATE/state.tmp"
    mv "$STATE/state.tmp" "$STATE/state"
fi
# Rebind the DNS sockets only when their outgoing interface changes.
pending="$STATE/dns-rebind.args"
pid=$(cat "$STATE/dnsmasq.pid" 2>/dev/null || true)
running_dns() {
    [ -n "$pid" ] && [ "$(cat "/proc/$pid/comm" 2>/dev/null)" = dnsmasq ] &&
        tr '\0' '\n' < "/proc/$pid/cmdline" | grep -Fqx -- "--pid-file=$STATE/dnsmasq.pid"
}
if running_dns && tr '\0' '\n' < "/proc/$pid/cmdline" | grep '^--server=' | grep -Fvq -- "@$NEXT"; then
    umask 077
    {
        IFS= read -r -d '' exe
        [ "$exe" = /system/bin/dnsmasq ] || exit 1
        while IFS= read -r -d '' arg; do
            case "$arg" in --server=*@*) arg="${arg%@*}@$NEXT";; esac
            printf '%s\0' "$arg"
        done
    } < "/proc/$pid/cmdline" > "$pending.tmp"
    xargs -0 /system/bin/dnsmasq --test < "$pending.tmp" >/dev/null 2>&1
    mv "$pending.tmp" "$pending"
    kill "$pid"
    n=0
    while running_dns && [ "$n" -lt 30 ]; do sleep .1; n=$((n+1)); done
    if running_dns; then exit 1; fi
fi
if [ -s "$pending" ]; then
    pid=$(cat "$STATE/dnsmasq.pid" 2>/dev/null || true)
    if ! running_dns; then xargs -0 /system/bin/dnsmasq < "$pending" >/dev/null 2>&1; fi
    rm -f "$pending"
fi
sample=${GW%.*}.2
[ "$sample" != "$GW" ] || sample=${GW%.*}.3
ip -4 route get 1.1.1.1 from "$sample" iif "$AP" | grep -q "dev $NEXT " || { echo "Маршрут клиента не проходит через $NEXT"; exit 1; }
echo "OK $NEXT"
