#!/system/bin/sh
# Only fixed, validated plan variables. Never print a command, node, native stderr or raw device output.
set -eu
WORK=$1
ACTION=$2
. "$WORK/plan.sh"
MODE=${MODE:-ROOT_TPROXY}
ENGINE=${ENGINE:-SING_BOX}
CONFIG_FILE=${CONFIG_FILE:-$WORK/config.json}
# A probe of a new selection must not overwrite the running session's cleanup plan.
if [ "$ACTION" = probe ]; then MODE=${3:-$MODE}; ENGINE=${4:-$ENGINE}; fi
export PATH=/system/bin:/system/xbin:/vendor/bin:/data/adb/ksu/bin:/data/adb/magisk:$PATH
fail() { echo "$1"; exit 1; }
case "$ENGINE" in SING_BOX|MIHOMO|XRAY) ;; *) fail ROOT_ENGINE_UNSUPPORTED;; esac
case "$MODE" in
    ROOT_TPROXY) CAPTURE=tproxy;;
    ROOT_REDIRECT) CAPTURE=redirect;;
    ROOT_TUN|ROOT_TUN2SOCKS) CAPTURE=tun;;
    ROOT_EBPF|ROOT_BPF2SOCKS) CAPTURE=bpf;;
    *) fail ROOT_METHOD_UNSUPPORTED;;
esac
USES_BRIDGE=0
case "$MODE:$ENGINE" in ROOT_TUN2SOCKS:*|ROOT_BPF2SOCKS:*|ROOT_TUN:XRAY) USES_BRIDGE=1;; esac
CHANNEL_COUNT=0
for channel_uid in $CHANNEL_UIDS; do CHANNEL_COUNT=$((CHANNEL_COUNT + 1)); done
[ "$CHANNEL_COUNT" -le 128 ] || fail ROOT_TOO_MANY_UIDS
GATE_SEQUENCE=0
ipt() { "$FAMILY" -w 5 "$@"; }
exists() { ipt -t "$1" -nL "$2" >/dev/null 2>&1; }
newchain() { exists "$1" "$2" || ipt -t "$1" -N "$2"; }
link() {
    linkrules=$(ipt -t "$1" -S "$2") || return 1
    firstlink=$(printf '%s\n' "$linkrules" | awk '$1 == "-A" { print; exit }')
    # Restore priority by inserting before a displaced hook. Never detach protection first.
    [ "$firstlink" = "-A $2 -j $3" ] || ipt -t "$1" -I "$2" 1 -j "$3"
}
unlink() {
    while ipt -t "$1" -C "$2" -j "$3" 2>/dev/null; do ipt -t "$1" -D "$2" -j "$3" || return 1; done
}
# All children before their parent; no system chain is ever flushed.
removechain() {
    # A failed listing is not evidence that an owned chain disappeared.
    chainrules=$(ipt -t "$1" -S) || return 1
    if printf '%s\n' "$chainrules" | grep -q "^-N $2$"; then
        ipt -t "$1" -F "$2" && ipt -t "$1" -X "$2"
    fi
}
# Dump all tables: an absent private table is valid; a failed dump is not.
readroutes() {
    allroutes=$(ip -4 route show table all) || return 1
    if routes=$(ip -4 route show table 20200 2>/dev/null); then return 0; fi
    # Some ip versions fail on an absent table. Accept only a complete dump proving absence;
    # an unknown table alias could name 20200, so it cannot prove that cleanup succeeded.
    if printf '%s\n' "$allroutes" | awk '{ for (i = 1; i < NF; i++) if ($i == "table") { t = $(i + 1); if (t == "20200" || (t !~ /^[0-9]+$/ && t != "local" && t != "main" && t != "default")) bad = 1 } } END { exit !bad }'; then return 1; fi
    routes=''
}
starttime() {
    [ -r "/proc/$1/stat" ] || return 1
    statline=$(cat "/proc/$1/stat") || return 1
    statline="${statline##*) }"
    set -- $statline
    [ "$#" -ge 20 ] || return 1
    [ "$1" != Z ] || return 1
    shift 19
    printf '%s' "$1"
}
alive() {
    [ -f "$WORK/$1.pid" ] || return 1
    read -r savedpid savedstart < "$WORK/$1.pid"
    case "$savedpid:$savedstart" in *[!0-9:]*|:*) return 1;; esac
    [ "$(starttime "$savedpid" 2>/dev/null)" = "$savedstart" ]
}
killone() {
    if alive "$1"; then
        kill "$savedpid" || return 1
        n=0
        while alive "$1"; do
            n=$((n + 1))
            if [ "$n" -eq 30 ]; then kill -9 "$savedpid" || return 1; fi
            [ "$n" -le 50 ] || return 1
            sleep 0.1
        done
    fi
    rm -f "$WORK/$1.pid"
}
# Same UID scope for IPv4, IPv6, gate and capture. No unknown identity falls through to direct.
scope() {
    table=$1 chain=$2 target=$3
    ipt -t "$table" -A "$chain" -m owner --uid-owner 0 -j RETURN
    ipt -t "$table" -A "$chain" -m owner --uid-owner 2000 -j RETURN
    ipt -t "$table" -A "$chain" -m owner --uid-owner "$APP_UID" -j RETURN
    ipt -t "$table" -A "$chain" -m addrtype --dst-type LOCAL -j RETURN
    if [ "$SCOPE" = allow ]; then
        for uid in $SCOPE_UIDS; do ipt -t "$table" -A "$chain" -m owner --uid-owner "$uid" -j "$target"; done
    else
        for uid in $SCOPE_UIDS; do ipt -t "$table" -A "$chain" -m owner --uid-owner "$uid" -j RETURN; done
        ipt -t "$table" -A "$chain" -j "$target"
    fi
}
removegates() {
    # Per-command staging chains are built off-hook. Never flush an attached scope after a crash.
    allrules=$(ipt -t filter -S) || return 1
    gates=$(printf '%s\n' "$allrules" | awk '$1 == "-N" && $2 ~ /^YB_R_NEXT_[0-9]+(_[0-9]+)?$/ { print $2 }')
    for oldgate in $gates; do unlink filter YB_R_GUARD "$oldgate"; removechain filter "$oldgate"; done
}
gate() {
    GATE_SEQUENCE=$((GATE_SEQUENCE + 1))
    for FAMILY in iptables ip6tables; do
        # This independent chain is never rebuilt while attached. Insert before any old policy.
        newchain filter YB_R_HOLD
        link filter YB_R_HOLD DROP
        newchain filter YB_R_GUARD
        link filter OUTPUT YB_R_GUARD
        if [ "$FAMILY" = iptables ]; then
            for proto in tcp udp; do
                ipt -t filter -C YB_R_GUARD -p "$proto" -d 127.0.0.1 --dport 12380:12508 -m mark ! --mark 0x01000000/0x01000000 -j DROP 2>/dev/null ||
                    ipt -t filter -I YB_R_GUARD 1 -p "$proto" -d 127.0.0.1 --dport 12380:12508 -m mark ! --mark 0x01000000/0x01000000 -j DROP
            done
        fi
        # Hold the previous scope while rebuilding; then protect the new scope as a union.
        if exists filter YB_R_SCOPE; then link filter YB_R_SCOPE YB_R_HOLD; fi
        nextchain=YB_R_NEXT_$$_$GATE_SEQUENCE
        exists filter "$nextchain" && fail ROOT_RULE_CONFLICT
        ipt -t filter -N "$nextchain"
        scope filter "$nextchain" YB_R_HOLD
        link filter YB_R_GUARD "$nextchain"
    done
}
# Rebuild an attached drop scope even after a partially completed stop removed old chains.
block() { gate; }

cleanprobe() {
    if [ -f "$WORK/probe.owned" ]; then
        for FAMILY in iptables ip6tables; do removechain mangle YB_R_PROBE; done
        rm -f "$WORK/probe.owned"
    fi
}
probe() {
    [ "$(id -u)" = 0 ] || fail ROOT_PERMISSION_DENIED
    for tool in ip iptables ip6tables readlink nohup; do command -v "$tool" >/dev/null 2>&1 || fail ROOT_TOOL_MISSING; done
    readroutes || fail ROOT_KERNEL_UNSUPPORTED
    ip -4 rule show >/dev/null || fail ROOT_KERNEL_UNSUPPORTED
    cleanprobe
    for FAMILY in iptables ip6tables; do
        if exists mangle YB_R_PROBE; then fail ROOT_RULE_CONFLICT; fi
    done
    : > "$WORK/probe.owned"
    for FAMILY in iptables ip6tables; do
        ipt -t mangle -N YB_R_PROBE || fail ROOT_KERNEL_UNSUPPORTED
        ok=1
        ipt -t mangle -A YB_R_PROBE -m owner --uid-owner "$APP_UID" -j MARK --set-xmark 0x01000000/0x01000000 || ok=0
        ipt -t mangle -A YB_R_PROBE -m connmark --mark 0x59550000/0xffff0000 -j CONNMARK --set-xmark 0x59550000/0xffffffff || ok=0
        ipt -t mangle -A YB_R_PROBE -m addrtype --dst-type LOCAL -j RETURN || ok=0
        if [ "$FAMILY" = iptables ]; then
            ipt -t mangle -A YB_R_PROBE -p tcp -j TPROXY --on-ip 127.0.0.1 --on-port 12380 --tproxy-mark 0x01000000/0x01000000 || ok=0
            ipt -t mangle -A YB_R_PROBE -p udp -j TPROXY --on-ip 127.0.0.1 --on-port 12380 --tproxy-mark 0x01000000/0x01000000 || ok=0
        fi
        removechain mangle YB_R_PROBE || fail ROOT_CLEANUP_FAILED
        if [ "$ok" != 1 ]; then rm -f "$WORK/probe.owned"; fail ROOT_KERNEL_UNSUPPORTED; fi
    done
    rm -f "$WORK/probe.owned"
    echo ROOT_PROBE_OK
}
install() {
    # owned is created BEFORE the first mutation; failures retain journal and firewall responsibility.
    if [ ! -f "$WORK/owned" ]; then
        for FAMILY in iptables ip6tables; do
            for table in filter mangle; do
                rules=$(ipt -t "$table" -S) || fail ROOT_RULE_CONFLICT
                if printf '%s\n' "$rules" | grep -Eq 'YB_R_|0x1000000|0x5955'; then fail ROOT_RULE_CONFLICT; fi
            done
        done
        rules=$(ip -4 rule show) || fail ROOT_RULE_CONFLICT
        if printf '%s\n' "$rules" | grep -Eq '^900[01]:|lookup 20200|fwmark 0x1000000'; then fail ROOT_RULE_CONFLICT; fi
        readroutes || fail ROOT_RULE_CONFLICT
        [ -z "$routes" ] || fail ROOT_RULE_CONFLICT
    fi
    : > "$WORK/owned"
    gate
    killone supervisor || fail ROOT_CLEANUP_FAILED
    killone core || fail ROOT_CLEANUP_FAILED
    FAMILY=iptables
    unlink mangle OUTPUT YB_R_OUT
    unlink mangle PREROUTING YB_R_PRE
    for c in YB_R_OUT YB_R_CLASS YB_R_PRE; do removechain mangle "$c"; done
    for FAMILY in iptables ip6tables; do
        unlink filter YB_R_GUARD YB_R_SCOPE
        removechain filter YB_R_SCOPE
        removechain filter YB_R_PASS
        newchain filter YB_R_PASS
        if [ "$FAMILY" = iptables ]; then
            ipt -t filter -A YB_R_PASS -m mark --mark 0x01000000/0x01000000 -o lo -j RETURN
        fi
        ipt -t filter -A YB_R_PASS -j DROP
        newchain filter YB_R_SCOPE
        scope filter YB_R_SCOPE YB_R_PASS
        link filter YB_R_SCOPE YB_R_HOLD
        link filter YB_R_GUARD YB_R_SCOPE
        removegates
    done
    FAMILY=iptables
    for c in YB_R_OUT YB_R_CLASS YB_R_PRE; do newchain mangle "$c"; done
    scope mangle YB_R_OUT YB_R_CLASS
    ipt -t mangle -A YB_R_CLASS -p tcp -j CONNMARK --set-xmark 0x59550000/0xffffffff
    ipt -t mangle -A YB_R_CLASS -p udp -j CONNMARK --set-xmark 0x59550000/0xffffffff
    slot=0
    for uid in $CHANNEL_UIDS; do
        slot=$((slot + 1)); ct=$((0x59550000 + slot)); port=$((12380 + slot))
        for protocol in tcp udp; do
            ipt -t mangle -A YB_R_CLASS -p "$protocol" -m owner --uid-owner "$uid" -j CONNMARK --set-xmark "$ct/0xffffffff"
            ipt -t mangle -A YB_R_PRE -i lo -m mark --mark 0x01000000/0x01000000 -m connmark --mark "$ct/0xffffffff" -p "$protocol" -j TPROXY --on-ip 127.0.0.1 --on-port "$port" --tproxy-mark 0x01000000/0x01000000
        done
    done
    for protocol in tcp udp; do
        ipt -t mangle -A YB_R_CLASS -p "$protocol" -j MARK --set-xmark 0x01000000/0x01000000
        ipt -t mangle -A YB_R_PRE -i lo -m mark --mark 0x01000000/0x01000000 -m connmark --mark 0x59550000/0xffffffff -p "$protocol" -j TPROXY --on-ip 127.0.0.1 --on-port 12380 --tproxy-mark 0x01000000/0x01000000
    done
    # Reject unexpected traffic on the capture route, including unrecognized connmark.
    ipt -t mangle -A YB_R_PRE -i lo -m mark --mark 0x01000000/0x01000000 -j DROP
    ip -4 route replace local 0.0.0.0/0 dev lo table 20200
    rules=$(ip -4 rule show) || fail ROOT_RULE_INSTALL_FAILED
    if ! printf '%s\n' "$rules" | grep -q '^9001:.*fwmark 0x1000000/0x1000000.*unreachable'; then
        ip -4 rule add pref 9001 fwmark 0x01000000/0x01000000 unreachable
    fi
    rules=$(ip -4 rule show) || fail ROOT_RULE_INSTALL_FAILED
    if ! printf '%s\n' "$rules" | grep -q '^9000:.*fwmark 0x1000000/0x1000000.*lookup 20200'; then
        ip -4 rule add pref 9000 fwmark 0x01000000/0x01000000 lookup 20200
    fi
    link mangle PREROUTING YB_R_PRE
    link mangle OUTPUT YB_R_OUT
    recordpolicy || fail ROOT_RULE_INSTALL_FAILED
    echo ROOT_RULES_INSTALLED
}
listeners() {
    alive core || return 1
    corepid=$savedpid
    for port in $PORTS; do
        hexport=$(printf '%04X' "$port")
        for proto in tcp udp; do
            found=0
            while read -r sl local remote st queues timers retr uid timeout inode rest; do
                [ "$local" = "0100007F:$hexport" ] || continue
                if [ "$proto" = tcp ]; then [ "$st" = 0A ] || continue; else [ "$st" = 07 ] || continue; fi
                for fd in /proc/"$corepid"/fd/*; do
                    if [ "$(readlink "$fd" 2>/dev/null)" = "socket:[$inode]" ]; then found=1; break; fi
                done
            done < "/proc/net/$proto"
            [ "$found" = 1 ] || return 1
        done
    done
}
# Preserve the canonical private rules installed by successful commands. Checking hooks alone
# misses flushed UID scopes or a removed IPv6 DROP. Do not include netd's unrelated chains.
privatepolicy() {
    policy=$(ipt -t "$1" -S) || return 1
    printf '%s\n' "$policy" | awk -v table="$1" '
        $1 == "-A" && $2 == "OUTPUT" && !output++ {
            if (NF != 4 || $3 != "-j" || $4 != (table == "filter" ? "YB_R_GUARD" : "YB_R_OUT")) bad = 1
        }
        table == "mangle" && $1 == "-A" && $2 == "PREROUTING" && !prerouting++ {
            if (NF != 4 || $3 != "-j" || $4 != "YB_R_PRE") bad = 1
        }
        ($1 == "-N" || $1 == "-A") && $2 ~ /^YB_R_/ {
            # The temporary full-block gate is removed only after readiness verification.
            if ($1 == "-A" && $2 == "YB_R_SCOPE" && $3 == "-j" && $4 == "YB_R_HOLD") next
            print
        }
        END { if (bad || !output || (table == "mangle" && !prerouting)) exit 1 }'
}
recordpolicy() {
    for FAMILY in iptables ip6tables; do
        for table in filter mangle; do
            [ "$FAMILY:$table" != ip6tables:mangle ] || continue
            policy=$(privatepolicy "$table") || return 1
            printf '%s\n' "$policy" > "$WORK/policy.$FAMILY.$table.next" || return 1
            mv -f "$WORK/policy.$FAMILY.$table.next" "$WORK/policy.$FAMILY.$table" || return 1
        done
    done
}
checkpolicy() {
    for FAMILY in iptables ip6tables; do
        for table in filter mangle; do
            [ "$FAMILY:$table" != ip6tables:mangle ] || continue
            expected=$(cat "$WORK/policy.$FAMILY.$table") || return 1
            actual=$(privatepolicy "$table") || return 1
            [ -n "$expected" ] && [ "$actual" = "$expected" ] || return 1
        done
    done
}
verify() {
    # Explicit returns also work when callers use this function in an if/&& context.
    listeners || return 1
    checkpolicy || return 1
    FAMILY=iptables
    ipt -t mangle -C OUTPUT -j YB_R_OUT || return 1
    ipt -t mangle -C PREROUTING -j YB_R_PRE || return 1
    rules=$(ip -4 rule show) || return 1
    printf '%s\n' "$rules" | grep -q '^9000:.*fwmark 0x1000000/0x1000000.*lookup 20200' || return 1
    printf '%s\n' "$rules" | grep -q '^9001:.*fwmark 0x1000000/0x1000000.*unreachable' || return 1
    readroutes || return 1
    printf '%s\n' "$routes" | grep -q '^local default dev lo ' || return 1
    for FAMILY in iptables ip6tables; do
        ipt -t filter -C OUTPUT -j YB_R_GUARD || return 1
        ipt -t filter -C YB_R_GUARD -j YB_R_SCOPE || return 1
    done
}
stopall() {
    cleanprobe
    if [ -f "$WORK/owned" ]; then
        gate
        killone supervisor || fail ROOT_CLEANUP_FAILED
        killone core || fail ROOT_CLEANUP_FAILED
        FAMILY=iptables
        unlink mangle OUTPUT YB_R_OUT
        unlink mangle PREROUTING YB_R_PRE
        for c in YB_R_OUT YB_R_CLASS YB_R_PRE; do removechain mangle "$c"; done
        while :; do
            rules=$(ip -4 rule show) || fail ROOT_CLEANUP_FAILED
            printf '%s\n' "$rules" | grep -q '^9000:.*fwmark 0x1000000/0x1000000.*lookup 20200' || break
            ip -4 rule del pref 9000 fwmark 0x01000000/0x01000000 lookup 20200
        done
        while :; do
            rules=$(ip -4 rule show) || fail ROOT_CLEANUP_FAILED
            printf '%s\n' "$rules" | grep -q '^9001:.*fwmark 0x1000000/0x1000000.*unreachable' || break
            ip -4 rule del pref 9001 fwmark 0x01000000/0x01000000 unreachable
        done
        readroutes || fail ROOT_CLEANUP_FAILED
        if printf '%s\n' "$routes" | grep -q '^local default dev lo '; then ip -4 route del local 0.0.0.0/0 dev lo table 20200; fi
        readroutes || fail ROOT_CLEANUP_FAILED
        [ -z "$routes" ] || fail ROOT_CLEANUP_FAILED
        for FAMILY in iptables ip6tables; do
            unlink filter OUTPUT YB_R_GUARD
            removegates
            for c in YB_R_GUARD YB_R_SCOPE YB_R_PASS YB_R_HOLD; do removechain filter "$c"; done
        done
        rm -f "$WORK/owned" "$WORK/fault" "$WORK"/policy.iptables.* "$WORK"/policy.ip6tables.*
    fi
    echo ROOT_CLEANUP_CONFIRMED
}
# Mutations serialize across su invocations; mkdir is atomic on Android, no flock dependency.
[ "$ACTION" = supervise ] || {
    if ! mkdir "$WORK/control.lock" 2>/dev/null; then
        read -r lockpid lockstart < "$WORK/control.lock/owner" || fail ROOT_RULE_CONFLICT
        [ "$(starttime "$lockpid" 2>/dev/null)" != "$lockstart" ] || fail ROOT_RULE_CONFLICT
        rm -f "$WORK/control.lock/owner"
        rmdir "$WORK/control.lock" || fail ROOT_RULE_CONFLICT
        mkdir "$WORK/control.lock" || fail ROOT_RULE_CONFLICT
    fi
    echo "$$ $(starttime "$$")" > "$WORK/control.lock/owner"
    trap 'rm -f "$WORK/control.lock/owner"; rmdir "$WORK/control.lock"' EXIT
}
case "$ACTION" in
    probe) probe ;;
    install) install ;;
    verify) verify || fail ROOT_LISTENER_UNCONFIRMED; echo ROOT_LISTENERS_CONFIRMED ;;
    release) verify; for FAMILY in iptables ip6tables; do unlink filter YB_R_SCOPE YB_R_HOLD; done; echo ROOT_RUNNING ;;
    block)
        if [ -f "$WORK/owned" ]; then
            block
            killone supervisor || fail ROOT_CLEANUP_FAILED
            killone core || fail ROOT_CLEANUP_FAILED
        fi
        echo ROOT_BLOCKED ;;
    stop) stopall ;;
    launch)
        [ -x "$CORE" ] || fail ROOT_CORE_UNAVAILABLE
        "$CORE" check -D "$WORK" -c "$WORK/config.json" >/dev/null 2>&1 || fail ROOT_CONFIG_INVALID
        rm -f "$WORK/fault"
        nohup /system/bin/sh "$WORK/control.sh" "$WORK" supervise </dev/null >/dev/null 2>&1 &
        supervisorpid=$!
        echo "$supervisorpid $(starttime "$supervisorpid")" > "$WORK/supervisor.pid"
        echo ROOT_LAUNCH_REQUESTED ;;
    supervise)
        trap 'block; killone core; echo ROOT_PROCESS_DIED > "$WORK/fault"; exit' TERM INT HUP
        export YUY_ROOT_EVENTS="$WORK/events"
        "$CORE" run -D "$WORK" -c "$WORK/config.json" </dev/null >/dev/null 2>&1 &
        corepid=$!
        echo "$corepid $(starttime "$corepid")" > "$WORK/core.pid"
        while [ "$(starttime "$OWNER_PID" 2>/dev/null)" = "$OWNER_START" ] && alive core; do
            heartbeat=$(cat "$WORK/heartbeat" 2>/dev/null) || break
            case "$heartbeat" in ''|*[!0-9]*) break;; esac
            read -r uptime rest < /proc/uptime
            uptime="${uptime%%.*}"
            [ "$uptime" -ge "$heartbeat" ] && [ "$((uptime - heartbeat))" -le 12 ] || break
            sleep 2
        done
        block
        killone core
        echo ROOT_PROCESS_DIED > "$WORK/fault" ;;
    *) fail ROOT_RULE_CONFLICT ;;
esac
