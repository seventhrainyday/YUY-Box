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
[ "$TUN_NAME" = yuyrtun ] || fail ROOT_RULE_CONFLICT
USES_BRIDGE=0
case "$MODE:$ENGINE" in ROOT_TUN2SOCKS:*|ROOT_BPF2SOCKS:*|ROOT_TUN:XRAY) USES_BRIDGE=1;; esac
CHANNEL_COUNT=0
for channel_uid in $CHANNEL_UIDS; do CHANNEL_COUNT=$((CHANNEL_COUNT + 1)); done
[ "$CHANNEL_COUNT" -le 128 ] || fail ROOT_TOO_MANY_UIDS
GATE_SEQUENCE=0
LOCAL4_READY=0 LOCAL6_READY=0 LOCAL4_FALLBACK=0 LOCAL6_FALLBACK=0
LOCAL4_ADDRESSES='' LOCAL6_ADDRESSES=''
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
                ipt -t filter -C YB_R_GUARD -p "$proto" -d 127.0.0.1 --dport 12380:12508 -m owner ! --uid-owner 0 -m conntrack ! --ctstate DNAT -m mark ! --mark 0x01000000/0x01000000 -j DROP 2>/dev/null ||
                    ipt -t filter -I YB_R_GUARD 1 -p "$proto" -d 127.0.0.1 --dport 12380:12508 -m owner ! --uid-owner 0 -m conntrack ! --ctstate DNAT -m mark ! --mark 0x01000000/0x01000000 -j DROP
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
    for marker in bpf.state core.pid bridge.pid supervisor.pid; do
        if [ -f "$WORK/$marker" ]; then : > "$WORK/owned"; break; fi
    done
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
    # owned is created BEFORE the first mutation; failures retain journal and firewall responsibility.
    if [ ! -f "$WORK/owned" ]; then
        for FAMILY in iptables ip6tables; do
            for table in filter mangle nat; do
                case "$FAMILY:$table" in ip6tables:mangle|ip6tables:nat) continue;; esac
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
            ipt -t filter -A YB_R_PASS -m mark --mark 0x01000000/0x01000000 -o "$capturedev" -j RETURN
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
        slot=$((slot + 1)); ct=$((0x59550000 + slot)); port=$((12380 + slot))
        if [ "$CAPTURE" = redirect ]; then
            ipt -t nat -A YB_R_DNS -p tcp -m owner --uid-owner "$uid" -j REDIRECT --to-ports "$port"
        elif [ "$CAPTURE" = tproxy ]; then
            for protocol in tcp udp; do
                ipt -t mangle -A YB_R_CLASS -p "$protocol" -m owner --uid-owner "$uid" -j CONNMARK --set-xmark "$ct/0xffffffff"
                ipt -t mangle -A YB_R_PRE -i lo -m mark --mark 0x01000000/0x01000000 -m connmark --mark "$ct/0xffffffff" -p "$protocol" -j TPROXY --on-ip 127.0.0.1 --on-port "$port" --tproxy-mark 0x01000000/0x01000000
            done
        else
            fail ROOT_APP_RULE_UNSUPPORTED
        fi
    done
    if [ "$CAPTURE" = redirect ]; then
        ipt -t nat -A YB_R_DNS -p tcp -j REDIRECT --to-ports 12380
    else
        for protocol in tcp udp; do
            ipt -t mangle -A YB_R_CLASS -p "$protocol" -j MARK --set-xmark 0x01000000/0x01000000
            if [ "$CAPTURE" = tproxy ]; then
                ipt -t mangle -A YB_R_PRE -i lo -m mark --mark 0x01000000/0x01000000 -m connmark --mark 0x59550000/0xffffffff -p "$protocol" -j TPROXY --on-ip 127.0.0.1 --on-port 12380 --tproxy-mark 0x01000000/0x01000000
            fi
        done
    fi
    # Missing TC programs and unknown connmarks cannot fall through to direct.
    ipt -t mangle -A YB_R_PRE -i lo -m mark --mark 0x01000000/0x01000000 -j DROP
    if [ "$CAPTURE" = tun ]; then
        # The TUN appears only after launch. The lower unreachable rule protects
        # the empty table until the confirmed process owns and configures it.
        readroutes || fail ROOT_RULE_INSTALL_FAILED
        if printf '%s\n' "$routes" | grep -q '^local default dev lo '; then
            ip -4 route del local 0.0.0.0/0 dev lo table 20200
        fi
    else
        ip -4 route replace local 0.0.0.0/0 dev lo table 20200
    fi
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
    printf '%s\n' "$rules" | grep -q '^9000:.*fwmark 0x1000000/0x1000000.*lookup 20200' || return 1
    printf '%s\n' "$rules" | grep -q '^9001:.*fwmark 0x1000000/0x1000000.*unreachable' || return 1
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
    if [ -f "$WORK/owned" ]; then gate; fi
    cleanprobe
    if [ -f "$WORK/owned" ]; then
        killone supervisor || fail ROOT_CLEANUP_FAILED
        detachbpf || fail ROOT_CLEANUP_FAILED
        killone bridge || fail ROOT_CLEANUP_FAILED
        killone core || fail ROOT_CLEANUP_FAILED
        clearcapture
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
        if printf '%s\n' "$routes" | grep -Eq "^default dev $TUN_NAME( |$)"; then ip -4 route del default dev "$TUN_NAME" table 20200; fi
        readroutes || fail ROOT_CLEANUP_FAILED
        [ -z "$routes" ] || fail ROOT_CLEANUP_FAILED
        [ ! -e "/sys/class/net/$TUN_NAME" ] || fail ROOT_CLEANUP_FAILED
        for FAMILY in iptables ip6tables; do
            unlink filter OUTPUT YB_R_GUARD
            removegates
            for c in YB_R_GUARD YB_R_SCOPE YB_R_PASS YB_R_HOLD; do removechain filter "$c"; done
        done
        rm -f "$WORK/owned" "$WORK/fault" "$WORK"/policy.iptables.* "$WORK"/policy.ip6tables.* "$WORK"/local-addresses.[46] "$WORK"/local-addresses.[46].next
    fi
    for marker in owned probe.owned bpf.state core.pid bridge.pid supervisor.pid; do
        [ ! -e "$WORK/$marker" ] || fail ROOT_CLEANUP_FAILED
    done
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
                ip -4 route replace default dev "$TUN_NAME" table 20200 || supervisor_error ROOT_RULE_INSTALL_FAILED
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
    *) fail ROOT_RULE_CONFLICT ;;
esac
