#!/system/bin/sh
# Only fixed, validated plan variables. Probe diagnostics use a bounded wire protocol;
# Android must redact its command/stderr records before storing or displaying them.
# Never print configuration or node data.
set -eu
umask 077
WORK=$1
ACTION=$2
. "$WORK/plan.sh"
MODE=${MODE:-ROOT_TPROXY}
ENGINE=${ENGINE:-SING_BOX}
CONFIG=${CONFIG:-${CONFIG_FILE:-$WORK/config.json}}
BRIDGE=${BRIDGE:-${CORE%/*}/libyuyroot_bridge.so}
BRIDGE_CONFIG=${BRIDGE_CONFIG:-$WORK/bridge.yaml}
BPF=${YUY_ROOT_BPF:-${BPF:-${CORE%/*}/libyuyroot_bpf.so}}
TUN_NAME=${TUN_NAME:-yuyrtun}
GEO_DIR=${GEO_DIR:-$WORK}
DNS_PORT=12509
TUN_ADDRESS=172.19.0.1/30
# A probe of a new selection must not overwrite the running session's cleanup plan.
if [ "$ACTION" = probe ]; then MODE=${3:-$MODE}; ENGINE=${4:-$ENGINE}; fi
export PATH=/system/bin:/system/xbin:/vendor/bin:/data/adb/ksu/bin:/data/adb/magisk:$PATH
fail() { echo "$1"; exit 1; }
case "$ENGINE" in SING_BOX|MIHOMO|XRAY) ;; *) fail ROOT_ENGINE_UNSUPPORTED;; esac
[ "$MODE:$ENGINE" != ROOT_EBPF:XRAY ] || fail ROOT_ENGINE_UNSUPPORTED
case "$MODE" in
    ROOT_TPROXY) CAPTURE=tproxy;;
    ROOT_REDIRECT) CAPTURE=redirect;;
    ROOT_TUN|ROOT_TUN2SOCKS) CAPTURE=tun;;
    ROOT_EBPF|ROOT_BPF2SOCKS) CAPTURE=bpf;;
    *) fail ROOT_MODE_UNSUPPORTED;;
esac
USES_BRIDGE=0
case "$MODE:$ENGINE" in ROOT_TUN2SOCKS:*|ROOT_BPF2SOCKS:*|ROOT_TUN:XRAY) USES_BRIDGE=1;; esac
CHANNEL_COUNT=0
for channel_uid in $CHANNEL_UIDS; do CHANNEL_COUNT=$((CHANNEL_COUNT + 1)); done
[ "$CHANNEL_COUNT" -le 128 ] || fail ROOT_TOO_MANY_UIDS
GATE_SEQUENCE=0
LOCAL4_READY=0 LOCAL6_READY=0 LOCAL4_FALLBACK=0 LOCAL6_FALLBACK=0
LOCAL4_ADDRESSES='' LOCAL6_ADDRESSES=''
PACKET_MARK=16777216 CONNMARK_BASE=1498742784 ROUTE_PREF=9000 BLOCK_PREF=9001 ROUTE_TABLE=20200
NETWORK_SAVED=0
ROUTING_OWNED=0
conflict() {
    # Only locally generated identifiers and numeric summaries enter this protocol.
    printf 'ROOT_RULE_CONFLICT kind=%s summary=%s\n' "$1" "$2" >&2
    fail ROOT_RULE_CONFLICT
}
networkformat() {
    MARK_HEX=$(printf '0x%x' "$PACKET_MARK")
    MARK_MATCH="$MARK_HEX/$MARK_HEX"
    CONNMARK_HEX=$(printf '0x%x' "$CONNMARK_BASE")
    export YUY_ROOT_CAPTURE_MARK=$PACKET_MARK
}
loadnetwork() {
    [ -e "$WORK/network.state" ] || { networkformat; return; }
    [ ! -L "$WORK/network.state" ] || conflict ownership network_state_symlink
    network_fields=$(cat "$WORK/network.state") || conflict ownership network_state_unreadable
    if printf '%s\n' "$network_fields" | awk -v uid="$APP_UID" '
        NF { if (++lines != 1 || NF != 7 || $1 != "v1" || $2 != uid) exit 1
            for (i = 2; i <= 7; i++) if ($i !~ /^[0-9]+$/) exit 1
            mark = $3 + 0; while (mark > 1 && mark % 2 == 0) mark /= 2
            if (mark != 1 || $3 < 16777216 || $3 > 1073741824 || $4 < 1493172224 || $4 > 1509883904 || $4 % 65536 != 0 || $5 < 2 || $5 > 32000 || $6 != $5 + 1 || $7 < 20200 || $7 > 20455) exit 1
        } END { if (lines != 1) exit 1 }'; then :; else conflict ownership network_state_invalid; fi
    read -r network_version network_uid PACKET_MARK CONNMARK_BASE ROUTE_PREF BLOCK_PREF ROUTE_TABLE <<EOF
$network_fields
EOF
    NETWORK_SAVED=1
    ROUTING_OWNED=1
    networkformat
}
savenetwork() {
    printf 'v1 %s %s %s %s %s %s\n' "$APP_UID" "$PACKET_MARK" "$CONNMARK_BASE" "$ROUTE_PREF" "$BLOCK_PREF" "$ROUTE_TABLE" > "$WORK/network.state.next" || return 1
    mv -f "$WORK/network.state.next" "$WORK/network.state" || return 1
    NETWORK_SAVED=1
}
loadnetwork
[ "$TUN_NAME" = yuyrtun ] || conflict interface tun_name_mismatch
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
    if routes=$(ip -4 route show table "$ROUTE_TABLE" 2>/dev/null); then return 0; fi
    # Some ip versions fail on an absent table. Accept only a complete dump proving absence;
    # resolve other applications' table aliases numerically before checking the selected ID.
    # A failed numeric dump or an unresolved alias cannot prove that cleanup succeeded.
    if printf '%s\n' "$allroutes" | awk '{ for (i = 1; i < NF; i++) if ($i == "table") { t = $(i + 1); if (t !~ /^[0-9]+$/ && t != "local" && t != "main" && t != "default") alias = 1 } } END { exit !alias }'; then
        allroutes=$(ip -4 -N route show table all) || return 1
    fi
    if printf '%s\n' "$allroutes" | awk -v selected="$ROUTE_TABLE" '{ for (i = 1; i < NF; i++) if ($i == "table") { t = $(i + 1); if (t == selected || (t !~ /^[0-9]+$/ && t != "local" && t != "main" && t != "default")) bad = 1 } } END { exit !bad }'; then return 1; fi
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
processgone() {
    [ -d "/proc/$savedpid" ] || return 0
    # A denied/failed proc read is not proof that a privileged backend exited.
    statline=$(cat "/proc/$savedpid/stat") || return 1
    statline="${statline##*) }"
    set -- $statline
    [ "$#" -ge 20 ] || return 1
    processstate=$1
    shift 19
    [ "$processstate" = Z ] || [ "$1" != "$savedstart" ]
}
killone() {
    if [ -f "$WORK/$1.pid" ]; then
        read -r savedpid savedstart < "$WORK/$1.pid" || return 1
        case "$savedpid:$savedstart" in *[!0-9:]*|:*|*:) return 1;; esac
        [ "$savedpid" -gt 1 ] && [ "$savedstart" -gt 0 ] || return 1
    fi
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
    if [ -f "$WORK/$1.pid" ]; then processgone || return 1; fi
    rm -f "$WORK/$1.pid"
}
# Enumerate addresses, never their connected subnets. Reject an unparseable dump instead of
# substituting an empty bypass. Exclude our late-created TUN from the changing network snapshot.
parselocals() {
    awk -v version="$local_version" -v tun="$TUN_NAME" '
        function ipv4(value, parts, n, i) {
            n = split(value, parts, "."); if (n != 4) return 0
            for (i = 1; i <= n; i++) if (parts[i] !~ /^[0-9]+$/ || parts[i] + 0 > 255) return 0
            return 1
        }
        NF {
            if ($1 !~ /^[0-9]+:$/ || $3 != (version == 4 ? "inet" : "inet6")) { bad = 1; next }
            n = split($4, address, "/")
            if (n != 2 || address[2] !~ /^[0-9]+$/ || address[2] + 0 > (version == 4 ? 32 : 128)) { bad = 1; next }
            if (version == 4) {
                if (!ipv4(address[1])) { bad = 1; next }
                if (address[1] ~ /^127\./) loopback = 1
            } else if (address[1] !~ /^[0-9a-fA-F:]+$/ || address[1] !~ /:/) { bad = 1; next }
            name = $2; sub(/@.*/, "", name)
            if (name != tun) print tolower(address[1]) (version == 4 ? "/32" : "/128")
        }
        END { if (bad || (version == 4 && !loopback)) exit 1 }'
}
readlocals() {
    local_version=$1
    if [ "$ACTION" = probe ]; then
        probe_run "${FAMILY}_local_addresses" ROOT_PROBE_LOCAL_BYPASS_FAILED ip -o "-$local_version" addr show || return 1
        local_dump=$(cat "$PROBE_TMP/out") || return 1
    else
        local_dump=$(ip -o "-$local_version" addr show) || return 1
    fi
    if local_parsed=$(printf '%s\n' "$local_dump" | parselocals); then :; else
        if [ "$ACTION" = probe ]; then
            probe_report "${FAMILY}_local_addresses_parse" ROOT_PROBE_LOCAL_BYPASS_FAILED 1 'Invalid local interface address inventory' ip -o "-$local_version" addr show
        fi
        return 1
    fi
    if LOCAL_ADDRESSES=$(printf '%s\n' "$local_parsed" | LC_ALL=C sort -u); then :; else
        if [ "$ACTION" = probe ]; then
            probe_report "${FAMILY}_local_addresses_sort" ROOT_PROBE_LOCAL_BYPASS_FAILED 1 'Cannot normalize local interface address inventory' sort -u
        fi
        return 1
    fi
}
localrule() {
    if [ "$ACTION" = probe ]; then
        probe_run "${FAMILY}_local_bypass" ROOT_PROBE_LOCAL_BYPASS_FAILED "$FAMILY" -w 5 "$@"
    else
        ipt "$@"
    fi
}
# The same local exemption is tested in probe and installed in every gate/capture scope.
# Reserved non-unicast destinations do not imply a blanket RFC1918/ULA/LAN exemption.
localbypass() {
    local_table=$1 local_chain=$2
    if [ "$FAMILY" = iptables ]; then
        local_reserved='0.0.0.0/32 127.0.0.0/8 224.0.0.0/4 255.255.255.255/32'
    else
        local_reserved='::/128 ::1/128 ff00::/8'
    fi
    for local_destination in $local_reserved; do
        localrule -t "$local_table" -A "$local_chain" -d "$local_destination" -j RETURN || return 1
    done
    if [ "$ACTION" = probe ]; then
        if probe_capture "$FAMILY" -w 5 -t "$local_table" -A "$local_chain" -m addrtype --dst-type LOCAL -j RETURN; then return 0; fi
    else
        if ipt -t "$local_table" -A "$local_chain" -m addrtype --dst-type LOCAL -j RETURN >/dev/null 2>&1; then return 0; fi
    fi
    if [ "$FAMILY" = iptables ]; then
        if [ "$LOCAL4_READY" = 0 ]; then readlocals 4 || return 1; LOCAL4_ADDRESSES=$LOCAL_ADDRESSES; LOCAL4_READY=1; fi
        local_addresses=$LOCAL4_ADDRESSES
        if [ "$CAPTURE" = tun ] || [ "$CAPTURE" = bpf ]; then local_addresses="$local_addresses 172.19.0.1/32"; fi
        LOCAL4_FALLBACK=1
    else
        if [ "$LOCAL6_READY" = 0 ]; then readlocals 6 || return 1; LOCAL6_ADDRESSES=$LOCAL_ADDRESSES; LOCAL6_READY=1; fi
        local_addresses=$LOCAL6_ADDRESSES
        LOCAL6_FALLBACK=1
    fi
    for local_destination in $local_addresses; do
        # A removed interface address must never become a physical-network bypass.
        localrule -t "$local_table" -A "$local_chain" -d "$local_destination" -o lo -j RETURN || return 1
    done
    printf 'ROOT_LOCAL_BYPASS_FALLBACK family=%s table=%s strategy=interface_addresses\n' "$FAMILY" "$local_table"
}
recordlocals() {
    for local_version in 4 6; do
        if [ "$local_version" = 4 ]; then local_active=$LOCAL4_FALLBACK; local_addresses=$LOCAL4_ADDRESSES
        else local_active=$LOCAL6_FALLBACK; local_addresses=$LOCAL6_ADDRESSES; fi
        if [ "$local_active" = 1 ]; then
            printf '%s\n' "$local_addresses"
        else printf 'native-addrtype\n'; fi > "$WORK/local-addresses.$local_version.next" || return 1
        mv -f "$WORK/local-addresses.$local_version.next" "$WORK/local-addresses.$local_version" || return 1
    done
}
checklocals() {
    for local_check_version in 4 6; do
        local_expected=$(cat "$WORK/local-addresses.$local_check_version") || return 1
        if [ "$local_expected" != native-addrtype ]; then
            readlocals "$local_check_version" || return 1
            [ "$LOCAL_ADDRESSES" = "$local_expected" ] || return 1
        fi
    done
}
# Same UID scope for IPv4, IPv6, gate and capture. No unknown identity falls through to direct.
scope() {
    table=$1 chain=$2 target=$3
    ipt -t "$table" -A "$chain" -m owner --uid-owner 0 -j RETURN
    ipt -t "$table" -A "$chain" -m owner --uid-owner 2000 -j RETURN
    ipt -t "$table" -A "$chain" -m owner --uid-owner "$APP_UID" -j RETURN
    localbypass "$table" "$chain" || return 1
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
                # The bridge runs as root. Marking its SOCKS connection with the capture mark
                # would feed it back into the TC backend, so only UID 0 gets this exception.
                ipt -t filter -C YB_R_GUARD -p "$proto" -d 127.0.0.1 --dport 12380:12508 -m owner ! --uid-owner 0 -m conntrack ! --ctstate DNAT -m mark ! --mark "$MARK_MATCH" -j DROP 2>/dev/null ||
                    ipt -t filter -I YB_R_GUARD 1 -p "$proto" -d 127.0.0.1 --dport 12380:12508 -m owner ! --uid-owner 0 -m conntrack ! --ctstate DNAT -m mark ! --mark "$MARK_MATCH" -j DROP
            done
        fi
        # Hold the previous scope while rebuilding; then protect the new scope as a union.
        if exists filter YB_R_SCOPE; then link filter YB_R_SCOPE YB_R_HOLD; fi
        nextchain=YB_R_NEXT_$$_$GATE_SEQUENCE
        while exists filter "$nextchain"; do
            GATE_SEQUENCE=$((GATE_SEQUENCE + 1))
            [ "$GATE_SEQUENCE" -le 256 ] || conflict chain "family:$FAMILY,table:filter,chain:$nextchain"
            nextchain=YB_R_NEXT_$$_$GATE_SEQUENCE
        done
        ipt -t filter -N "$nextchain"
        scope filter "$nextchain" YB_R_HOLD
        link filter YB_R_GUARD "$nextchain"
    done
}
# Rebuild an attached drop scope even after a partially completed stop removed old chains.
block() { gate; }

# Only failed probe commands enter this protocol. Child stdout (routes/rules) is never logged.
# Every stderr line is prefixed, including CR-delimited lines, so it cannot forge a result code.
probe_report() {
    probe_step=$1 probe_error=$2 probe_exit=$3 probe_stderr=$4
    shift 4
    [ -n "$PROBE_FIRST_ERROR" ] || PROBE_FIRST_ERROR=$probe_error
    printf 'ROOT_PROBE_FAILURE step=%s code=%s exit=%s\n' "$probe_step" "$probe_error" "$probe_exit"
    probe_command=$(printf '%s ' "$@" | tr '\r\n' '  ' | head -c 2048)
    printf 'ROOT_PROBE_COMMAND %s\n' "$probe_command"
    if [ -z "$probe_stderr" ]; then
        printf 'ROOT_PROBE_STDERR <empty>\n'
    else
        { printf '%s' "$probe_stderr" | head -c 4096; printf '\n'; } | tr '\r' '\n' | sed -n '1,16s/^/ROOT_PROBE_STDERR /p;17s/.*/ROOT_PROBE_STDERR <truncated>/p;17q'
        if [ "${#probe_stderr}" -gt 4096 ]; then printf 'ROOT_PROBE_STDERR <truncated>\n'; fi
    fi
}
probe_capture() {
    if "$@" >"$PROBE_TMP/out" 2>"$PROBE_TMP/err"; then return 0; else return "$?"; fi
}
probe_run() {
    probe_run_step=$1 probe_run_error=$2
    shift 2
    if probe_capture "$@"; then return 0; else probe_run_exit=$?; fi
    probe_run_stderr=$(head -c 4097 "$PROBE_TMP/err")
    probe_report "$probe_run_step" "$probe_run_error" "$probe_run_exit" "$probe_run_stderr" "$@"
    return 1
}
probe_removechain() {
    probe_table=$1
    probe_run "${FAMILY}_${probe_table}_cleanup_list" ROOT_PROBE_CLEANUP_FAILED "$FAMILY" -w 5 -t "$probe_table" -S || return 1
    if grep -q '^-N YB_R_PROBE$' "$PROBE_TMP/out"; then
        probe_run "${FAMILY}_${probe_table}_cleanup_flush" ROOT_PROBE_CLEANUP_FAILED "$FAMILY" -w 5 -t "$probe_table" -F YB_R_PROBE || return 1
        probe_run "${FAMILY}_${probe_table}_cleanup_delete" ROOT_PROBE_CLEANUP_FAILED "$FAMILY" -w 5 -t "$probe_table" -X YB_R_PROBE || return 1
    fi
}
# Diagnostics alone do not claim network ownership. Reclaim only this private, fixed file set;
# never recurse into an unknown directory or follow a symlink.
cleanprobefiles() {
    for probe_directory in "$WORK"/probe.diagnostic.*; do
        [ "$probe_directory" != "${PROBE_TMP:-}" ] || continue
        probe_directory_name=${probe_directory##*/}
        probe_directory_pid=${probe_directory_name#probe.diagnostic.}
        case "$probe_directory_pid" in ''|*[!0-9]*) continue;; esac
        [ -e "$probe_directory" ] || [ -L "$probe_directory" ] || continue
        if [ "$ACTION" = probe ]; then
            probe_run diagnostic_symlink ROOT_PROBE_CLEANUP_FAILED test ! -L "$probe_directory" || return 1
            probe_run diagnostic_files ROOT_PROBE_CLEANUP_FAILED rm -f "$probe_directory/out" "$probe_directory/err" || return 1
            probe_run diagnostic_directory ROOT_PROBE_CLEANUP_FAILED rmdir "$probe_directory" || return 1
        else
            [ ! -L "$probe_directory" ] || return 1
            rm -f "$probe_directory/out" "$probe_directory/err" || return 1
            rmdir "$probe_directory" || return 1
        fi
    done
}
probe_finish() {
    PROBE_FINISH_ATTEMPTED=1
    if probe_finish_stderr=$(rm -f "$PROBE_TMP/out" "$PROBE_TMP/err" 2>&1); then :; else
        probe_finish_exit=$?
        probe_report diagnostic_files ROOT_PROBE_CLEANUP_FAILED "$probe_finish_exit" "$probe_finish_stderr" rm -f "$PROBE_TMP/out" "$PROBE_TMP/err"
        return 1
    fi
    if probe_finish_stderr=$(rmdir "$PROBE_TMP" 2>&1); then :; else
        probe_finish_exit=$?
        probe_report diagnostic_directory ROOT_PROBE_CLEANUP_FAILED "$probe_finish_exit" "$probe_finish_stderr" rmdir "$PROBE_TMP"
        return 1
    fi
    PROBE_TMP_OWNED=0
}
cleanprobe() {
    if [ -f "$WORK/probe.owned" ]; then
        if [ "$ACTION" = probe ]; then
            probe_run cleanup_version ROOT_PROBE_CLEANUP_FAILED cat "$WORK/probe.owned" || return 1
            probe_version=$(cat "$PROBE_TMP/out")
        else probe_version=$(cat "$WORK/probe.owned") || return 1; fi
        case "$probe_version" in
            probe-v2) probe_objects='iptables:filter ip6tables:filter iptables:mangle iptables:nat';;
            '') probe_objects='iptables:mangle ip6tables:mangle iptables:nat';;
            *)
                if [ "$ACTION" = probe ]; then
                    probe_report cleanup_version ROOT_PROBE_CLEANUP_FAILED 0 'Unrecognized probe ownership journal' cat "$WORK/probe.owned"
                fi
                return 1;;
        esac
        for probe_object in $probe_objects; do
            FAMILY=${probe_object%%:*}; probe_cleanup_table=${probe_object#*:}
            if [ "$ACTION" = probe ]; then probe_removechain "$probe_cleanup_table" || return 1
            else removechain "$probe_cleanup_table" YB_R_PROBE || return 1; fi
        done
        if [ "$ACTION" = probe ]; then
            probe_run cleanup_journal ROOT_PROBE_CLEANUP_FAILED rm -f "$WORK/probe.owned" || return 1
        else rm -f "$WORK/probe.owned" || return 1; fi
    fi
    cleanprobefiles
}
probe_abort() {
    # Cleanup diagnostics follow the original error; neither the first failure nor ownership is lost.
    cleanprobe || :
    probe_finish || :
    fail "$PROBE_FIRST_ERROR"
}
probe_absent() {
    probe_absent_table=$1
    probe_run "${FAMILY}_${probe_absent_table}_inspect" ROOT_PROBE_CHAIN_FAILED "$FAMILY" -w 5 -t "$probe_absent_table" -S || return 1
    if grep -q '^-N YB_R_PROBE$' "$PROBE_TMP/out"; then
        probe_report "${FAMILY}_${probe_absent_table}_conflict" ROOT_PROBE_CONFLICT_FAILED 0 '' "$FAMILY" -w 5 -t "$probe_absent_table" -S
        return 1
    fi
}
probe() {
    PROBE_FIRST_ERROR=''
    PROBE_TMP="$WORK/probe.diagnostic.$$"
    PROBE_TMP_OWNED=0
    PROBE_FINISH_ATTEMPTED=0
    umask 077
    if probe_init_stderr=$(mkdir -m 700 "$PROBE_TMP" 2>&1); then PROBE_TMP_OWNED=1; else
        probe_init_exit=$?
        probe_report diagnostic_directory ROOT_PROBE_STORAGE_FAILED "$probe_init_exit" "$probe_init_stderr" mkdir -m 700 "$PROBE_TMP"
        fail "$PROBE_FIRST_ERROR"
    fi
    probe_run identity ROOT_PROBE_IDENTITY_FAILED id -u || probe_abort
    if [ "$(cat "$PROBE_TMP/out")" != 0 ]; then
        probe_report identity ROOT_PROBE_IDENTITY_FAILED 0 '' id -u
        probe_abort
    fi
    for tool in ip iptables ip6tables readlink nohup; do
        probe_run "tool_$tool" ROOT_PROBE_TOOL_FAILED command -v "$tool" || probe_abort
    done
    cleanprobefiles || probe_abort
    probe_run route_all ROOT_PROBE_ROUTE_FAILED ip -4 route show table all || probe_abort
    allroutes=$(cat "$PROBE_TMP/out")
    if probe_capture ip -4 route show table 20200; then routes=$(cat "$PROBE_TMP/out"); else
        probe_route_exit=$?
        # A missing private table is valid only when the complete dump proves its absence.
        if printf '%s\n' "$allroutes" | awk '{ for (i = 1; i < NF; i++) if ($i == "table") { t = $(i + 1); if (t == "20200" || (t !~ /^[0-9]+$/ && t != "local" && t != "main" && t != "default")) bad = 1 } } END { exit !bad }'; then
            probe_report route_private ROOT_PROBE_ROUTE_FAILED "$probe_route_exit" "$(head -c 4097 "$PROBE_TMP/err")" ip -4 route show table 20200
            probe_abort
        fi
        routes=''
    fi
    probe_run policy_rules ROOT_PROBE_RULE_FAILED ip -4 rule show || probe_abort
    if [ "$CAPTURE" = tun ] || [ "$CAPTURE" = bpf ]; then
        probe_run tun_device ROOT_PROBE_TUN_FAILED test -c /dev/net/tun || probe_abort
        if [ -e "/sys/class/net/$TUN_NAME" ] && [ ! -f "$WORK/owned" ]; then
            probe_report tun_conflict ROOT_PROBE_CONFLICT_FAILED 0 '' test -e "/sys/class/net/$TUN_NAME"
            probe_abort
        fi
    fi
    if [ "$CAPTURE" = bpf ]; then
        probe_run bpf_executable ROOT_PROBE_BPF_FAILED test -x "$BPF" || probe_abort
        probe_run bpf_capability ROOT_PROBE_BPF_FAILED "$BPF" probe || probe_abort
    fi
    cleanprobe || probe_abort
    for FAMILY in iptables ip6tables; do
        probe_absent filter || probe_abort
    done
    FAMILY=iptables; probe_absent mangle || probe_abort; probe_absent nat || probe_abort
    if probe_journal_stderr=$({ printf 'probe-v2\n' > "$WORK/probe.owned"; } 2>&1); then :; else
        probe_journal_exit=$?
        probe_report ownership_journal ROOT_PROBE_STORAGE_FAILED "$probe_journal_exit" "$probe_journal_stderr" printf 'probe-v2\n' '>' "$WORK/probe.owned"
        probe_abort
    fi
    for FAMILY in iptables ip6tables; do
        probe_run "${FAMILY}_filter_create" ROOT_PROBE_CHAIN_FAILED "$FAMILY" -w 5 -t filter -N YB_R_PROBE || probe_abort
        probe_run "${FAMILY}_owner" ROOT_PROBE_OWNER_FAILED "$FAMILY" -w 5 -t filter -A YB_R_PROBE -m owner --uid-owner "$APP_UID" -j RETURN || probe_abort
        localbypass filter YB_R_PROBE || probe_abort
        probe_run "${FAMILY}_filter_drop" ROOT_PROBE_FILTER_FAILED "$FAMILY" -w 5 -t filter -A YB_R_PROBE -j DROP || probe_abort
        probe_removechain filter || probe_abort
    done
    FAMILY=iptables
    for proto in tcp udp; do
        probe_run "ipv4_guard_$proto" ROOT_PROBE_FILTER_FAILED "$FAMILY" -w 5 -t filter -N YB_R_PROBE || probe_abort
        probe_run "ipv4_guard_$proto" ROOT_PROBE_FILTER_FAILED "$FAMILY" -w 5 -t filter -A YB_R_PROBE -p "$proto" -d 127.0.0.1 --dport 12380:12508 -m owner ! --uid-owner 0 -m conntrack ! --ctstate DNAT -m mark ! --mark 0x01000000/0x01000000 -j DROP || probe_abort
        probe_removechain filter || probe_abort
    done
    probe_run iptables_mangle_create ROOT_PROBE_CHAIN_FAILED "$FAMILY" -w 5 -t mangle -N YB_R_PROBE || probe_abort
    probe_run iptables_owner ROOT_PROBE_OWNER_FAILED "$FAMILY" -w 5 -t mangle -A YB_R_PROBE -m owner --uid-owner "$APP_UID" -j RETURN || probe_abort
    probe_run iptables_connmark ROOT_PROBE_CONNMARK_FAILED "$FAMILY" -w 5 -t mangle -A YB_R_PROBE -m connmark --mark 0x59550000/0xffff0000 -j CONNMARK --set-xmark 0x59550000/0xffffffff || probe_abort
    localbypass mangle YB_R_PROBE || probe_abort
    if [ "$CAPTURE" != redirect ]; then
        probe_run ipv4_mark ROOT_PROBE_MARK_FAILED "$FAMILY" -w 5 -t mangle -A YB_R_PROBE -j MARK --set-xmark 0x01000000/0x01000000 || probe_abort
    fi
    if [ "$CAPTURE" = tproxy ]; then
        probe_run tproxy_tcp ROOT_PROBE_TPROXY_TCP_FAILED "$FAMILY" -w 5 -t mangle -A YB_R_PROBE -p tcp -j TPROXY --on-ip 127.0.0.1 --on-port 12380 --tproxy-mark 0x01000000/0x01000000 || probe_abort
        probe_run tproxy_udp ROOT_PROBE_TPROXY_UDP_FAILED "$FAMILY" -w 5 -t mangle -A YB_R_PROBE -p udp -j TPROXY --on-ip 127.0.0.1 --on-port 12380 --tproxy-mark 0x01000000/0x01000000 || probe_abort
    fi
    probe_removechain mangle || probe_abort
    probe_run nat_create ROOT_PROBE_CHAIN_FAILED "$FAMILY" -w 5 -t nat -N YB_R_PROBE || probe_abort
    probe_run redirect_tcp ROOT_PROBE_REDIRECT_TCP_FAILED "$FAMILY" -w 5 -t nat -A YB_R_PROBE -p tcp --dport 53 -j REDIRECT --to-ports "$DNS_PORT" || probe_abort
    probe_run redirect_udp ROOT_PROBE_REDIRECT_UDP_FAILED "$FAMILY" -w 5 -t nat -A YB_R_PROBE -p udp --dport 53 -j REDIRECT --to-ports "$DNS_PORT" || probe_abort
    localbypass nat YB_R_PROBE || probe_abort
    probe_removechain nat || probe_abort
    probe_run cleanup_journal ROOT_PROBE_CLEANUP_FAILED rm -f "$WORK/probe.owned" || probe_abort
    probe_finish || fail "$PROBE_FIRST_ERROR"
    echo ROOT_PROBE_OK
}
# Cleanup does not depend on the new mode: a mode change removes its predecessor.
detachbpf() {
    if [ -f "$WORK/bpf.state" ]; then
        [ -x "$BPF" ] || return 1
        "$BPF" detach "$WORK" >/dev/null 2>&1 || return 1
        [ ! -e "$WORK/bpf.state" ] || return 1
    fi
}
adoptresidual() {
    for marker in network.state bpf.state core.pid bridge.pid supervisor.pid; do
        if [ -f "$WORK/$marker" ]; then : > "$WORK/owned"; break; fi
    done
}
inventorynetwork() {
    NETWORK_INVENTORY=''
    for FAMILY in iptables ip6tables; do
        for table in filter mangle nat; do
            if inspected=$(ipt -t "$table" -S 2>/dev/null); then :; else
                # These IPv6 tables are optional and never mutated by this backend.
                case "$FAMILY:$table" in ip6tables:mangle|ip6tables:nat) continue;; esac
                conflict inspect "family:$FAMILY,table:$table"
            fi
            NETWORK_INVENTORY="$NETWORK_INVENTORY
@@ $FAMILY $table
$inspected"
        done
    done
    inspected=$(ip -4 rule show) || conflict inspect policy_rules
    NETWORK_INVENTORY="$NETWORK_INVENTORY
@@ rules 4
$inspected"
    if inspected=$(ip -6 rule show 2>/dev/null); then
        NETWORK_INVENTORY="$NETWORK_INVENTORY
@@ rules 6
$inspected"
    fi
    inspected=$(ip -4 route show table all) || conflict inspect route_tables
    NETWORK_INVENTORY="$NETWORK_INVENTORY
@@ routes
$inspected"
}
recovernetwork() {
    # A missing allocation journal must never turn default values into ownership.
    # Recover the actual bit from our installed PASS chain, then find its unique
    # complete lookup+unreachable selector pair. Gate-only leftovers own no route.
    recovered=$(printf '%s\n' "$NETWORK_INVENTORY" | awk '
        function number(text, i,n,c) {
            if(text ~ /^0[xX]/) { text=tolower(substr(text,3));n=0;for(i=1;i<=length(text);i++){c=index("0123456789abcdef",substr(text,i,1))-1;if(c<0)return -1;n=n*16+c};return n }
            return text ~ /^[0-9]+$/ ? text+0 : -1
        }
        $1=="@@" { section=$2;family=$2;table=$3;version=$3;next }
        family=="iptables" && table=="filter" && $1=="-A" && ($2=="YB_R_PASS"||$2=="YB_R_GUARD") {
            for(i=3;i<NF;i++)if($i=="--mark") {
                split($(i+1),a,"/");v=number(a[1]);m=number(a[2])
                if(v!=m||v<16777216||v>1073741824)bad=1
                else if($2=="YB_R_PASS") { if(pass&&pass!=v)bad=1;pass=v } else guard=v
            }
        }
        family=="iptables" && table=="mangle" && $1=="-A" && $2=="YB_R_CLASS" {
            target="";for(i=3;i<NF;i++)if($i=="-j")target=$(i+1)
            for(i=3;i<NF;i++)if($i=="--set-xmark"&&target=="CONNMARK") { split($(i+1),a,"/");v=int(number(a[1])/65536)*65536;if(base&&base!=v)bad=1;base=v }
        }
        section=="rules" && version==4 && $1 ~ /^[0-9]+:$/ && $2=="from" && $3=="all" && $4=="fwmark" {
            split($5,a,"/");value=number(a[1]);mask=number(a[2]);pref=$1;sub(/:$/,"",pref)
            if(NF==7&&$6=="lookup"&&$7 ~ /^[0-9]+$/) { count++;rp[count]=pref+0;rv[count]=value;rm[count]=mask;rt[count]=$7+0 }
            if(NF==6&&$6=="unreachable") unreachable[pref+0 ":" value ":" mask]=1
        }
        END {
            if(bad) { print "error:inconsistent_private_marks";exit }
            mark=pass?pass:(guard?guard:16777216);if(!base)base=1498742784
            checked=mark;while(checked>1&&checked%2==0)checked/=2
            if(checked!=1||base<1493172224||base>1509883904) { print "error:private_marks_out_of_range";exit }
            for(i=1;i<=count;i++)if(pass&&rv[i]==pass&&rm[i]==pass&&unreachable[(rp[i]+1) ":" pass ":" pass]) {
                if(selected&&(priority!=rp[i]||route!=rt[i])) { print "error:ambiguous_private_policy";exit }
                selected=1;priority=rp[i];route=rt[i]
            }
            if(selected&&(priority<2||priority>32000||route<20200||route>20455)) { print "error:private_policy_out_of_range";exit }
            printf "%.0f %.0f %d %d %d %d\n",mark,base,selected?priority:9000,selected?priority+1:9001,selected?route:20200,selected
        }')
    case "$recovered" in error:*) conflict ownership "${recovered#error:}";; esac
    read -r PACKET_MARK CONNMARK_BASE ROUTE_PREF BLOCK_PREF ROUTE_TABLE ROUTING_OWNED <<EOF
$recovered
EOF
    networkformat
}
checkownership() {
    inventorynetwork
    # The complete reserved chain vocabulary and an owner-UID scope identify old
    # versions if their journal was lost. A similar prefix alone proves nothing.
    ownership=$(printf '%s\n' "$NETWORK_INVENTORY" | awk -v uid="$APP_UID" '
        function private(name) { return name ~ /^YB_R_(HOLD|GUARD|SCOPE|PASS|OUT|CLASS|PRE|NAT_OUT|DNS|NEXT_[0-9]+(_[0-9]+)?)$/ }
        $1 == "@@" { family=$2; table=$3; next }
        $1 == "-N" && $2 ~ /^YB_R_/ {
            if (!private($2)) { print "conflict:" family ":" table ":" $2; bad=1; exit }
            found=1;if(!first)first=family ":" table ":" $2
        }
        $1 == "-A" {
            if ($2 ~ /^YB_R_(SCOPE|OUT|NAT_OUT|NEXT_[0-9]+(_[0-9]+)?)$/) for (i=3;i<NF;i++) if ($i == "--uid-owner" && $(i+1) == uid && $(NF-1)=="-j" && $NF=="RETURN") signature=1
            for (i=3;i<NF;i++) if (($i == "-j" || $i == "-g") && $(i+1) ~ /^YB_R_/ && !private($2)) {
                target=$(i+1)
                valid=(NF==4&&$3=="-j"&&(($2=="OUTPUT"&&((table=="filter"&&target=="YB_R_GUARD")||(table=="mangle"&&target=="YB_R_OUT")||(table=="nat"&&target=="YB_R_NAT_OUT")))||($2=="PREROUTING"&&table=="mangle"&&target=="YB_R_PRE")))
                if(!valid) { print "conflict:" family ":" table ":external_reference_to_" target; bad=1; exit }
            }
        }
        END { if (!bad) print (found ? (signature ? "signature" : "unproven:" first) : "absent") }')
    case "$ownership" in
        conflict:*) conflict chain "${ownership#conflict:}";;
        unproven:*) [ -f "$WORK/owned" ] || [ "$NETWORK_SAVED" = 1 ] || conflict chain "${ownership#unproven:}";;
        signature)
            if [ ! -f "$WORK/owned" ]; then
                : > "$WORK/owned"
                printf 'ROOT_RULE_RECOVERED source=signature\n'
            fi;;
    esac
    if [ "$NETWORK_SAVED" = 0 ]; then
        recovernetwork
        if [ "$ROUTING_OWNED" = 1 ] && [ -f "$WORK/owned" ]; then savenetwork || fail ROOT_RULE_INSTALL_FAILED; fi
    fi
    if [ "$NETWORK_SAVED" = 1 ] && [ ! -f "$WORK/owned" ]; then
        : > "$WORK/owned"
        printf 'ROOT_RULE_RECOVERED source=journal\n'
    fi
}
selectnetwork() {
    inventorynetwork
    selection=$(printf '%s\n' "$NETWORK_INVENTORY" | awk '
        function number(text, i,n,c) {
            if (text ~ /^0[xX]/) { text=tolower(substr(text,3)); n=0; for(i=1;i<=length(text);i++) { c=index("0123456789abcdef",substr(text,i,1))-1; if(c<0) return -1; n=n*16+c }; return n }
            return text ~ /^[0-9]+$/ ? text+0 : -1
        }
        function band(a,b, n,p) { n=0;p=1;while(a>0&&b>0) { if(a%2&&b%2)n+=p;a=int(a/2);b=int(b/2);p*=2 };return n }
        function mark(text, conn, write, a,n,v,m) {
            n=split(text,a,"/");v=number(a[1]);m=n>1?number(a[2]):4294967295
            if(v<0||m<0||v>4294967295||m>4294967295) { malformed=1;return }
            if(conn) { cv[++cn]=v;cm[cn]=m } else { pv[++pn]=v;pm[pn]=write?m:0 }
        }
        $1=="@@" { section=$2;next }
        # Owned chains are rebuilt. Never ignore a mark in a system/third-party chain.
        ($1=="-N"||$1=="-A") && $2 ~ /^YB_R_/ { next }
        $1=="-A" {
            module="";target=""
            for(i=3;i<NF;i++) if($i=="-j") target=$(i+1)
            for(i=3;i<NF;i++) {
                if($i=="-m") module=$(i+1)
                if($i=="--mark") mark($(i+1),module=="connmark",0)
                if($i=="--tproxy-mark") mark($(i+1),0,1)
                if($i=="--set-xmark"||$i=="--set-mark") mark($(i+1),target=="CONNMARK",1)
                if($i=="--or-mark"||$i=="--xor-mark") mark($(i+1),target=="CONNMARK",0)
                if($i=="--and-mark") { v=number($(i+1)); if(v<0) malformed=1;else if(target=="CONNMARK") mark(4294967295-v,1,0);else mark(4294967295-v,0,0) }
            }
        }
        section=="rules" && $1 ~ /^[0-9]+:$/ {
            pref=$1;sub(/:$/,"",pref);pref+=0;usedpref[pref]=1
            hasmark=0
            for(i=2;i<NF;i++) {
                if($i=="fwmark") { mark($(i+1),0,0); hasmark=1 }
                if($i=="lookup"||$i=="table") usedtable[$(i+1)]=1
            }
            if(pref>0&&!hasmark&&(earliest==0||pref<earliest))earliest=pref
        }
        section=="routes" { for(i=1;i<NF;i++) if($i=="table") usedtable[$(i+1)]=1 }
        END {
            if(malformed) { print "error:mark_inventory";exit }
            for(markbit=16777216;markbit<=1073741824;markbit*=2) {
                busy=0;for(i=1;i<=pn;i++)if(band(pv[i],markbit)||band(pm[i],markbit))busy=1
                if(!busy)break
            }
            if(markbit>1073741824) { printf "error:packet_mark_pool_exhausted,count:%d,first:%.0f:%.0f:%.0f\n",pn,pv[1],pv[2],pv[3];exit }
            for(offset=0;offset<256;offset++) {
                base=(22784+(85+offset)%256)*65536;busy=0
                for(i=1;i<=cn;i++) for(slot=0;slot<=128;slot++) if(band(base+slot,cm[i])==band(cv[i],cm[i])) { busy=1;break }
                if(!busy)break
            }
            if(offset==256) { printf "error:connmark_pool_exhausted,count:%d,first:%.0f:%.0f:%.0f\n",cn,cv[1],cv[2],cv[3];exit }
            priority=9000
            if(earliest>0&&earliest<=priority+1) priority=int((earliest-2)/2)*2
            for(;priority>=2;priority-=2) if(!usedpref[priority]&&!usedpref[priority+1])break
            if(priority<2) { n=0;for(value in usedpref) { if(n<3)sample[++n]=value+0;total++ };printf "error:priority_pool_exhausted,count:%d,first:%d:%d:%d\n",total,sample[1],sample[2],sample[3];exit }
            for(table=20200;table<=20455;table++)if(!usedtable[table])break
            if(table>20455) { n=0;for(value in usedtable)if(value ~ /^[0-9]+$/) { if(n<3)sample[++n]=value+0;total++ };printf "error:table_pool_exhausted,count:%d,first:%d:%d:%d\n",total,sample[1],sample[2],sample[3];exit }
            printf "%.0f %.0f %d %d %d\n",markbit,base,priority,priority+1,table
        }')
    case "$selection" in error:*) conflict allocation "${selection#error:}";; esac
    read -r PACKET_MARK CONNMARK_BASE ROUTE_PREF BLOCK_PREF ROUTE_TABLE <<EOF
$selection
EOF
    # Named route-table aliases also have to be checked through their numeric ID.
    while :; do
        readroutes || conflict inspect "table:$ROUTE_TABLE"
        table_referenced=0
        if printf '%s\n' "$NETWORK_INVENTORY" | awk -v table="$ROUTE_TABLE" '
            $1=="@@" { section=$2; next }
            section=="rules" { for(i=1;i<NF;i++) if(($i=="lookup"||$i=="table")&&$(i+1)==table)found=1 }
            section=="routes" { for(i=1;i<NF;i++) if($i=="table"&&$(i+1)==table)found=1 }
            END { exit !found }'; then table_referenced=1; fi
        if [ -z "$routes" ] && [ "$table_referenced" = 0 ]; then break; fi
        [ "$ROUTE_TABLE" -lt 20455 ] || conflict allocation table_pool_exhausted,count:256,range:20200:20455
        ROUTE_TABLE=$((ROUTE_TABLE+1))
    done
    networkformat
    [ "$PACKET_MARK" = 16777216 ] || printf 'ROOT_RULE_AVOIDED kind=mark value=16777216\n'
    [ "$CONNMARK_BASE" = 1498742784 ] || printf 'ROOT_RULE_AVOIDED kind=connmark value=1498742784\n'
    [ "$ROUTE_PREF" = 9000 ] || printf 'ROOT_RULE_AVOIDED kind=priority value=9000\n'
    [ "$ROUTE_TABLE" = 20200 ] || printf 'ROOT_RULE_AVOIDED kind=table value=20200\n'
    savenetwork || fail ROOT_RULE_INSTALL_FAILED
    ROUTING_OWNED=1
    printf 'ROOT_RULE_SELECTED mark=%s connmark=%s table=%s priority=%s fallback_priority=%s\n' "$PACKET_MARK" "$CONNMARK_BASE" "$ROUTE_TABLE" "$ROUTE_PREF" "$BLOCK_PREF"
}
hasrule() {
    # Require the complete selector, not a substring that might match another owner.
    printf '%s\n' "$rules" | awk -v pref="$1:" -v mark="$MARK_MATCH" -v action="$2" -v table="$ROUTE_TABLE" '
        $1==pref && $2=="from" && $3=="all" && $4=="fwmark" && $5==mark {
            if(action=="lookup" && $6=="lookup" && $7==table && NF==7)found=1
            if(action=="unreachable" && $6=="unreachable" && NF==6)found=1
        } END { exit !found }'
}
clearrouting() {
    [ "$ROUTING_OWNED" = 1 ] || return 0
    while :; do
        rules=$(ip -4 rule show) || return 1
        hasrule "$ROUTE_PREF" lookup || break
        ip -4 rule del pref "$ROUTE_PREF" fwmark "$MARK_MATCH" lookup "$ROUTE_TABLE" || return 1
    done
    while :; do
        rules=$(ip -4 rule show) || return 1
        hasrule "$BLOCK_PREF" unreachable || break
        ip -4 rule del pref "$BLOCK_PREF" fwmark "$MARK_MATCH" unreachable || return 1
    done
    readroutes || return 1
    if printf '%s\n' "$routes" | grep -q '^local default dev lo '; then ip -4 route del local 0.0.0.0/0 dev lo table "$ROUTE_TABLE" || return 1; fi
    readroutes || return 1
    if printf '%s\n' "$routes" | grep -Eq "^default dev $TUN_NAME( |$)"; then ip -4 route del default dev "$TUN_NAME" table "$ROUTE_TABLE" || return 1; fi
    readroutes || return 1
    # Other programs may have added routes to the same table after allocation.
    # Only our exact local/TUN route is ours to remove; retain every other row.
    ! printf '%s\n' "$routes" | grep -Eq "^(local default dev lo |default dev $TUN_NAME( |$))"
}
clearcapture() {
    FAMILY=iptables
    unlink mangle OUTPUT YB_R_OUT
    unlink mangle PREROUTING YB_R_PRE
    unlink nat OUTPUT YB_R_NAT_OUT
    for c in YB_R_OUT YB_R_CLASS YB_R_PRE; do removechain mangle "$c"; done
    for c in YB_R_NAT_OUT YB_R_DNS; do removechain nat "$c"; done
}
install() {
    if [ "$CAPTURE" = tun ] || [ "$CAPTURE" = bpf ]; then
        [ "$CHANNEL_COUNT" -eq 0 ] || fail ROOT_APP_RULE_UNSUPPORTED
    fi
    checkownership
    # Retain the old fail-closed gate while replacing owned capture and routing.
    if [ -f "$WORK/owned" ]; then
        gate
        killone supervisor || fail ROOT_CLEANUP_FAILED
        detachbpf || fail ROOT_CLEANUP_FAILED
        killone bridge || fail ROOT_CLEANUP_FAILED
        killone core || fail ROOT_CLEANUP_FAILED
        clearcapture
        clearrouting || fail ROOT_CLEANUP_FAILED
        FAMILY=iptables
        for protocol in tcp udp; do
            while ipt -t filter -C YB_R_GUARD -p "$protocol" -d 127.0.0.1 --dport 12380:12508 -m owner ! --uid-owner 0 -m conntrack ! --ctstate DNAT -m mark ! --mark "$MARK_MATCH" -j DROP 2>/dev/null; do
                ipt -t filter -D YB_R_GUARD -p "$protocol" -d 127.0.0.1 --dport 12380:12508 -m owner ! --uid-owner 0 -m conntrack ! --ctstate DNAT -m mark ! --mark "$MARK_MATCH" -j DROP
            done
        done
    fi
    selectnetwork
    : > "$WORK/owned"
    gate
    killone supervisor || fail ROOT_CLEANUP_FAILED
    detachbpf || fail ROOT_CLEANUP_FAILED
    killone bridge || fail ROOT_CLEANUP_FAILED
    killone core || fail ROOT_CLEANUP_FAILED
    clearcapture
    for FAMILY in iptables ip6tables; do
        unlink filter YB_R_GUARD YB_R_SCOPE
        removechain filter YB_R_SCOPE
        removechain filter YB_R_PASS
        newchain filter YB_R_PASS
        if [ "$FAMILY" = iptables ]; then
            capturedev=lo
            [ "$CAPTURE" != tun ] || capturedev=$TUN_NAME
            ipt -t filter -A YB_R_PASS -m mark --mark "$MARK_MATCH" -o "$capturedev" -j RETURN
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
    ipt -t mangle -A YB_R_CLASS -p tcp -j CONNMARK --set-xmark "$CONNMARK_HEX/0xffffffff"
    ipt -t mangle -A YB_R_CLASS -p udp -j CONNMARK --set-xmark "$CONNMARK_HEX/0xffffffff"
    # All modes send managed DNS to the selected core. The core runs as root
    # and is excluded from OUTPUT capture, so its upstream queries cannot loop.
    for c in YB_R_NAT_OUT YB_R_DNS; do newchain nat "$c"; done
    scope nat YB_R_NAT_OUT YB_R_DNS
    for protocol in tcp udp; do
        ipt -t mangle -I YB_R_CLASS 1 -p "$protocol" --dport 53 -j RETURN
        ipt -t nat -A YB_R_DNS -p "$protocol" --dport 53 -j REDIRECT --to-ports "$DNS_PORT"
    done
    slot=0
    for uid in $CHANNEL_UIDS; do
        slot=$((slot + 1)); ct=$((CONNMARK_BASE + slot)); port=$((12380 + slot))
        if [ "$CAPTURE" = redirect ]; then
            ipt -t nat -A YB_R_DNS -p tcp -m owner --uid-owner "$uid" -j REDIRECT --to-ports "$port"
        elif [ "$CAPTURE" = tproxy ]; then
            for protocol in tcp udp; do
                ipt -t mangle -A YB_R_CLASS -p "$protocol" -m owner --uid-owner "$uid" -j CONNMARK --set-xmark "$ct/0xffffffff"
                ipt -t mangle -A YB_R_PRE -i lo -m mark --mark "$MARK_MATCH" -m connmark --mark "$ct/0xffffffff" -p "$protocol" -j TPROXY --on-ip 127.0.0.1 --on-port "$port" --tproxy-mark "$MARK_MATCH"
            done
        else
            fail ROOT_APP_RULE_UNSUPPORTED
        fi
    done
    if [ "$CAPTURE" = redirect ]; then
        ipt -t nat -A YB_R_DNS -p tcp -j REDIRECT --to-ports 12380
    else
        for protocol in tcp udp; do
            ipt -t mangle -A YB_R_CLASS -p "$protocol" -j MARK --set-xmark "$MARK_MATCH"
            if [ "$CAPTURE" = tproxy ]; then
                ipt -t mangle -A YB_R_PRE -i lo -m mark --mark "$MARK_MATCH" -m connmark --mark "$CONNMARK_HEX/0xffffffff" -p "$protocol" -j TPROXY --on-ip 127.0.0.1 --on-port 12380 --tproxy-mark "$MARK_MATCH"
            fi
        done
    fi
    # Missing TC programs and unknown connmarks cannot fall through to direct.
    ipt -t mangle -A YB_R_PRE -i lo -m mark --mark "$MARK_MATCH" -j DROP
    if [ "$CAPTURE" = tun ]; then
        # The TUN appears only after launch. The lower unreachable rule protects
        # the empty table until the confirmed process owns and configures it.
        readroutes || fail ROOT_RULE_INSTALL_FAILED
        if printf '%s\n' "$routes" | grep -q '^local default dev lo '; then
            ip -4 route del local 0.0.0.0/0 dev lo table "$ROUTE_TABLE"
        fi
    else
        ip -4 route replace local 0.0.0.0/0 dev lo table "$ROUTE_TABLE"
    fi
    rules=$(ip -4 rule show) || fail ROOT_RULE_INSTALL_FAILED
    if ! hasrule "$BLOCK_PREF" unreachable; then
        ip -4 rule add pref "$BLOCK_PREF" fwmark "$MARK_MATCH" unreachable
    fi
    rules=$(ip -4 rule show) || fail ROOT_RULE_INSTALL_FAILED
    if ! hasrule "$ROUTE_PREF" lookup; then
        ip -4 rule add pref "$ROUTE_PREF" fwmark "$MARK_MATCH" lookup "$ROUTE_TABLE"
    fi
    link mangle PREROUTING YB_R_PRE
    link mangle OUTPUT YB_R_OUT
    link nat OUTPUT YB_R_NAT_OUT
    recordlocals || fail ROOT_RULE_INSTALL_FAILED
    recordpolicy || fail ROOT_RULE_INSTALL_FAILED
    echo ROOT_RULES_INSTALLED
}
# A matching port alone cannot confirm ownership of a privileged backend.
socketinventory() {
    SOCKET_OWNER=$1
    SOCKET_INODES=' '
    # Walk the process once, rather than fork readlink for every UID channel/socket pair.
    for fd in /proc/"$SOCKET_OWNER"/fd/*; do
        descriptor=$(readlink "$fd" 2>/dev/null) || continue
        case "$descriptor" in socket:*)
            descriptor=${descriptor#socket:}; descriptor=${descriptor#?}; descriptor=${descriptor%?}
            case "$descriptor" in ''|*[!0-9]*) continue;; esac
            SOCKET_INODES="$SOCKET_INODES$descriptor ";;
        esac
    done
}
socketowned() {
    socketpid=$1; proto=$2; port=$3
    [ "$socketpid" = "$SOCKET_OWNER" ] || return 1
    hexport=$(printf '%04X' "$port")
    found=0
    while read -r sl local remote st queues timers retr uid timeout inode rest; do
        [ "$local" = "0100007F:$hexport" ] || continue
        if [ "$proto" = tcp ]; then [ "$st" = 0A ] || continue; else [ "$st" = 07 ] || continue; fi
        case "$SOCKET_INODES" in *" $inode "*) found=1;; esac
    done < "/proc/net/$proto"
    [ "$found" = 1 ]
}
tunowned() {
    tunprocess=core
    [ "$USES_BRIDGE" = 0 ] || tunprocess=bridge
    alive "$tunprocess" || return 1
    [ -e "/sys/class/net/$TUN_NAME/tun_flags" ] || return 1
    # The Linux TUN fdinfo associates the interface with the actual live process.
    for info in /proc/"$savedpid"/fdinfo/*; do
        if grep -Eq "^iff:[[:space:]]*$TUN_NAME$" "$info" 2>/dev/null; then return 0; fi
    done
    return 1
}
listeners() {
    alive core || return 1
    corepid=$savedpid
    socketinventory "$corepid"
    for proto in tcp udp; do socketowned "$corepid" "$proto" "$DNS_PORT" || return 1; done
    if [ "$CAPTURE" = tproxy ] || [ "$CAPTURE" = redirect ] || [ "$USES_BRIDGE" = 1 ]; then
        for port in $PORTS; do
            socketowned "$corepid" tcp "$port" || return 1
            # SOCKS UDP relay sockets are established by UDP ASSOCIATE, not at
            # listener startup. The bridge TUN and TCP SOCKS owner are both checked.
            if [ "$CAPTURE" = tproxy ]; then socketowned "$corepid" udp "$port" || return 1; fi
        done
    fi
    if [ "$CAPTURE" = tun ] || [ "$CAPTURE" = bpf ]; then tunowned || return 1; fi
    if [ "$CAPTURE" = bpf ]; then "$BPF" verify "$TUN_NAME" "$WORK" >/dev/null 2>&1 || return 1; fi
    alive core || return 1
}
# Preserve the canonical private rules installed by successful commands. Checking hooks alone
# misses flushed UID scopes or a removed IPv6 DROP. Do not include netd's unrelated chains.
privatepolicy() {
    policy=$(ipt -t "$1" -S) || return 1
    printf '%s\n' "$policy" | awk -v table="$1" '
        $1 == "-A" && $2 == "OUTPUT" && !output++ {
            if (NF != 4 || $3 != "-j" || $4 != (table == "filter" ? "YB_R_GUARD" : (table == "nat" ? "YB_R_NAT_OUT" : "YB_R_OUT"))) bad = 1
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
        for table in filter mangle nat; do
            case "$FAMILY:$table" in ip6tables:mangle|ip6tables:nat) continue;; esac
            policy=$(privatepolicy "$table") || return 1
            printf '%s\n' "$policy" > "$WORK/policy.$FAMILY.$table.next" || return 1
            mv -f "$WORK/policy.$FAMILY.$table.next" "$WORK/policy.$FAMILY.$table" || return 1
        done
    done
}
checkpolicy() {
    checklocals || return 1
    for FAMILY in iptables ip6tables; do
        for table in filter mangle nat; do
            case "$FAMILY:$table" in ip6tables:mangle|ip6tables:nat) continue;; esac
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
    ipt -t nat -C OUTPUT -j YB_R_NAT_OUT || return 1
    rules=$(ip -4 rule show) || return 1
    hasrule "$ROUTE_PREF" lookup || return 1
    hasrule "$BLOCK_PREF" unreachable || return 1
    readroutes || return 1
    if [ "$CAPTURE" = tun ]; then
        printf '%s\n' "$routes" | grep -Eq "^default dev $TUN_NAME( |$)" || return 1
        ip -4 addr show dev "$TUN_NAME" | grep -q 'inet 172.19.0.1/30 ' || return 1
    else
        printf '%s\n' "$routes" | grep -q '^local default dev lo ' || return 1
    fi
    for FAMILY in iptables ip6tables; do
        ipt -t filter -C OUTPUT -j YB_R_GUARD || return 1
        ipt -t filter -C YB_R_GUARD -j YB_R_SCOPE || return 1
    done
}
stopall() {
    # A partial journal loss must not leave a live backend or TC attachment behind.
    # These private identity records are independently verified by killone/helper.
    adoptresidual
    STOP_GATED=0
    if [ -f "$WORK/owned" ]; then gate; STOP_GATED=1; fi
    cleanprobe
    stop_residual=0
    if [ -f "$WORK/owned" ]; then stop_residual=1; else
        # Probe-only failure cleanup must not require capture tables that its
        # capability probe never reached. Inspect available tables without claiming
        # anything; actual private chains trigger the complete ownership check.
        for FAMILY in iptables ip6tables; do
            for table in filter mangle nat; do
                if stop_inspected=$(ipt -t "$table" -S 2>/dev/null); then
                    if printf '%s\n' "$stop_inspected" | awk '($1=="-N"||$1=="-A")&&$2~/^YB_R_/&&$2!="YB_R_PROBE" { found=1 } END { exit !found }'; then stop_residual=1; fi
                fi
            done
        done
    fi
    if [ "$stop_residual" = 1 ]; then checkownership; fi
    if [ -f "$WORK/owned" ]; then
        if [ "$STOP_GATED" = 0 ]; then gate; fi
        killone supervisor || fail ROOT_CLEANUP_FAILED
        detachbpf || fail ROOT_CLEANUP_FAILED
        killone bridge || fail ROOT_CLEANUP_FAILED
        killone core || fail ROOT_CLEANUP_FAILED
        clearcapture
        clearrouting || fail ROOT_CLEANUP_FAILED
        [ ! -e "/sys/class/net/$TUN_NAME" ] || fail ROOT_CLEANUP_FAILED
        for FAMILY in iptables ip6tables; do
            unlink filter OUTPUT YB_R_GUARD
            removegates
            for c in YB_R_GUARD YB_R_SCOPE YB_R_PASS YB_R_HOLD; do removechain filter "$c"; done
        done
        rm -f "$WORK/owned" "$WORK/network.state" "$WORK/network.state.next" "$WORK/fault" "$WORK"/policy.iptables.* "$WORK"/policy.ip6tables.* "$WORK"/local-addresses.[46] "$WORK"/local-addresses.[46].next
    fi
    # An interrupted atomic write has never authorized or applied its allocation.
    rm -f "$WORK/network.state.next" || fail ROOT_CLEANUP_FAILED
    for marker in owned network.state network.state.next probe.owned bpf.state core.pid bridge.pid supervisor.pid; do
        [ ! -e "$WORK/$marker" ] || fail ROOT_CLEANUP_FAILED
    done
    echo ROOT_CLEANUP_CONFIRMED
}
# Mutations serialize across su invocations; mkdir is atomic on Android, no flock dependency.
[ "$ACTION" = supervise ] || {
    if ! mkdir "$WORK/control.lock" 2>/dev/null; then
        read -r lockpid lockstart < "$WORK/control.lock/owner" || conflict lock owner_record_unreadable
        case "$lockpid:$lockstart" in *[!0-9:]*|:*|*:) conflict lock owner_record_invalid;; esac
        [ "$(starttime "$lockpid" 2>/dev/null)" != "$lockstart" ] || conflict lock live_control_command
        rm -f "$WORK/control.lock/owner"
        rmdir "$WORK/control.lock" || conflict lock stale_directory_not_empty
        mkdir "$WORK/control.lock" || conflict lock concurrent_control_command
    fi
    echo "$$ $(starttime "$$")" > "$WORK/control.lock/owner"
    trap 'if [ "${PROBE_TMP_OWNED:-0}" = 1 ] && [ "${PROBE_FINISH_ATTEMPTED:-0}" = 0 ]; then probe_finish || :; fi; rm -f "$WORK/control.lock/owner"; rmdir "$WORK/control.lock"' EXIT
}
case "$ACTION" in
    probe) probe ;;
    install) install ;;
    verify) verify || fail ROOT_LISTENER_UNCONFIRMED; echo ROOT_LISTENERS_CONFIRMED ;;
    release) verify; for FAMILY in iptables ip6tables; do unlink filter YB_R_SCOPE YB_R_HOLD; done; echo ROOT_RUNNING ;;
    block)
        adoptresidual
        if [ -f "$WORK/owned" ]; then
            block
            killone supervisor || fail ROOT_CLEANUP_FAILED
            detachbpf || fail ROOT_CLEANUP_FAILED
            killone bridge || fail ROOT_CLEANUP_FAILED
            killone core || fail ROOT_CLEANUP_FAILED
        fi
        echo ROOT_BLOCKED ;;
    stop) stopall ;;
    launch)
        [ -f "$WORK/owned" ] || fail ROOT_RULE_INSTALL_FAILED
        checkpolicy || fail ROOT_RULE_INSTALL_FAILED
        for FAMILY in iptables ip6tables; do
            ipt -t filter -C YB_R_SCOPE -j YB_R_HOLD || fail ROOT_RULE_INSTALL_FAILED
        done
        [ -x "$CORE" ] || fail ROOT_CORE_UNAVAILABLE
        [ "$USES_BRIDGE" = 0 ] || [ -x "$BRIDGE" ] || fail ROOT_CORE_UNAVAILABLE
        [ -d "$GEO_DIR" ] || fail ROOT_RESOURCES_UNAVAILABLE
        export XRAY_LOCATION_ASSET="$GEO_DIR"
        case "$ENGINE" in
            SING_BOX) "$CORE" check -D "$WORK" -c "$CONFIG" >/dev/null 2>&1 || fail ROOT_CONFIG_INVALID;;
            MIHOMO) "$CORE" -t -d "$GEO_DIR" -f "$CONFIG" >/dev/null 2>&1 || fail ROOT_CONFIG_INVALID;;
            XRAY) "$CORE" run -test -config "$CONFIG" >/dev/null 2>&1 || fail ROOT_CONFIG_INVALID;;
        esac
        : > "$WORK/fault"
        nohup /system/bin/sh "$WORK/control.sh" "$WORK" supervise </dev/null >/dev/null 2>&1 &
        supervisorpid=$!
        echo "$supervisorpid $(starttime "$supervisorpid")" > "$WORK/supervisor.pid"
        echo ROOT_LAUNCH_REQUESTED ;;
    supervise)
        supervisor_exit() {
            trap - EXIT TERM INT HUP
            [ -s "$WORK/fault" ] || echo ROOT_PROCESS_DIED > "$WORK/fault"
            block
            detachbpf
            killone bridge
            killone core
            exit 1
        }
        supervisor_error() { echo "$1" > "$WORK/fault"; exit 1; }
        trap supervisor_exit EXIT TERM INT HUP
        export YUY_ROOT_EVENTS="$WORK/events"
        export XRAY_LOCATION_ASSET="$GEO_DIR"
        cd "$WORK"
        case "$ENGINE" in
            SING_BOX) "$CORE" run -D "$WORK" -c "$CONFIG" </dev/null >/dev/null 2>&1 &;;
            MIHOMO) "$CORE" -d "$GEO_DIR" -f "$CONFIG" </dev/null >/dev/null 2>&1 &;;
            XRAY) "$CORE" run -config "$CONFIG" </dev/null >/dev/null 2>&1 &;;
        esac
        corepid=$!
        echo "$corepid $(starttime "$corepid")" > "$WORK/core.pid"
        if [ "$USES_BRIDGE" = 1 ]; then
            "$BRIDGE" "$BRIDGE_CONFIG" </dev/null >/dev/null 2>&1 &
            bridgepid=$!
            echo "$bridgepid $(starttime "$bridgepid")" > "$WORK/bridge.pid"
        fi
        if [ "$CAPTURE" = tun ] || [ "$CAPTURE" = bpf ]; then
            attempts=0
            until tunowned; do
                alive core || supervisor_error ROOT_PROCESS_DIED
                attempts=$((attempts + 1)); [ "$attempts" -le 40 ] || supervisor_error ROOT_LISTENER_UNCONFIRMED
                sleep 0.1
            done
            ip -4 addr replace "$TUN_ADDRESS" dev "$TUN_NAME" || supervisor_error ROOT_KERNEL_UNSUPPORTED
            ip link set dev "$TUN_NAME" up || supervisor_error ROOT_KERNEL_UNSUPPORTED
            if [ "$CAPTURE" = tun ]; then
                ip -4 route replace default dev "$TUN_NAME" table "$ROUTE_TABLE" || supervisor_error ROOT_RULE_INSTALL_FAILED
            else
                if "$BPF" attach "$TUN_NAME" "$WORK" >/dev/null 2>&1; then :; else
                    case "$?" in
                        2) supervisor_error ROOT_KERNEL_UNSUPPORTED;;
                        3) supervisor_error ROOT_RULE_CONFLICT;;
                        *) supervisor_error ROOT_RULE_INSTALL_FAILED;;
                    esac
                fi
            fi
        fi
        while [ "$(starttime "$OWNER_PID" 2>/dev/null)" = "$OWNER_START" ] && alive core; do
            checklocals || supervisor_error ROOT_NETWORK_CHANGED
            [ "$USES_BRIDGE" = 0 ] || alive bridge || break
            [ "$CAPTURE" != bpf ] || "$BPF" verify "$TUN_NAME" "$WORK" >/dev/null 2>&1 || break
            heartbeat=$(cat "$WORK/heartbeat" 2>/dev/null) || break
            case "$heartbeat" in ''|*[!0-9]*) break;; esac
            read -r uptime rest < /proc/uptime
            uptime="${uptime%%.*}"
            [ "$uptime" -ge "$heartbeat" ] && [ "$((uptime - heartbeat))" -le 12 ] || break
            sleep 2
        done
        exit 1 ;;
    *) conflict command unknown_action ;;
esac
