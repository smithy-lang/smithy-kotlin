#!/usr/bin/env bash
# Turns Intel's data operand independent timing (DOIT) mode on or off for the dudect timing tests.
#
# From Ice Lake on, Intel CPUs may time instructions by their data values unless DOIT mode is on, and Linux leaves it
# off. The mode is bit 0 of IA32_UARCH_MISC_CTL (MSR 0x1b01), and the CPU reports support for it in bit 12 of
# IA32_ARCH_CAPABILITIES (MSR 0x10a). Setting it needs root and the msr kernel module. The kernel logs a warning for
# each write to this MSR and marks itself tainted, and refuses the write under lockdown or msr.allow_writes=off.
#
#   dudect-doit.sh enable   sets the bit on every CPU where it can, and records the result as DUDECT_DOIT:
#                             enabled      the bit is set and reads back on every CPU
#                             unsupported  not an x86-64 Intel CPU, or the CPU doesn't report DOIT
#                             unavailable  DOIT may exist, but this job can't set it (no root, no msr module,
#                                          a hypervisor or kernel refused the write)
#                           DUDECT_DOIT goes to $GITHUB_ENV when set, and to stdout.
#   dudect-doit.sh disable  clears the bit on the CPUs where `enable` set it, then records DUDECT_DOIT=restored.
#                           Fails if a CPU can't be cleared.
#   dudect-doit.sh run -- <command...>
#                           enable, run the command with DUDECT_DOIT exported, then disable, even if the command
#                           fails or is interrupted. Exits with the command's status, or 1 if disable fails.
#
# DudectTimingTest reads DUDECT_DOIT. It fails if the value is `enabled` but values still time differently.
set -uo pipefail

ARCH_CAPABILITIES=$((0x10a))
UARCH_MISC_CTL=$((0x1b01))
# The CPUs whose bit `enable` changed from 0 to 1, one per line
STATE_FILE="${RUNNER_TEMP:-/tmp}/dudect-doit.state"

log() { echo "dudect-doit: $*" >&2; }

record() {
    echo "DUDECT_DOIT=$1"
    if [ -n "${GITHUB_ENV:-}" ]; then echo "DUDECT_DOIT=$1" >> "$GITHUB_ENV"; fi
}

cpus() { ls -d /dev/cpu/[0-9]* 2>/dev/null | sed 's|.*/||' | sort -n; }

# Prints MSR $2 of CPU $1 as an unsigned decimal, or fails
read_msr() {
    local value
    value=$(sudo -n dd if="/dev/cpu/$1/msr" bs=8 count=1 skip="$2" iflag=skip_bytes status=none 2>/dev/null |
        od -An -tu8 | tr -d ' ') || return 1
    [ -n "$value" ] || return 1
    echo "$value"
}

# Writes unsigned decimal $3 to MSR $2 of CPU $1, little-endian
write_msr() {
    local bytes="" i
    for i in 0 1 2 3 4 5 6 7; do bytes+=$(printf '\\x%02x' $((($3 >> (8 * i)) & 0xff))); done
    printf "$bytes" | sudo -n dd of="/dev/cpu/$1/msr" bs=8 seek="$2" oflag=seek_bytes conv=notrunc status=none 2>/dev/null
}

# Sets bit 0 of IA32_UARCH_MISC_CTL on CPU $1 to $2, keeping the other bits. Fails if it doesn't read back as $2.
set_doit() {
    local value
    value=$(read_msr "$1" "$UARCH_MISC_CTL") || return 1
    write_msr "$1" "$UARCH_MISC_CTL" $(((value & ~1) | $2)) || return 1
    value=$(read_msr "$1" "$UARCH_MISC_CTL") || return 1
    [ $((value & 1)) -eq "$2" ]
}

# Clears the bit on every CPU listed in the state file. Keeps the file, listing the CPUs left set, if any fail.
restore() {
    [ -f "$STATE_FILE" ] || return 0
    local cpu left=""
    while read -r cpu; do
        [ -n "$cpu" ] || continue
        set_doit "$cpu" 0 || left+="$cpu"$'\n'
    done < "$STATE_FILE"
    if [ -n "$left" ]; then
        printf '%s' "$left" > "$STATE_FILE"
        log "couldn't clear DOIT on CPUs $(echo $left); they're listed in $STATE_FILE"
        return 1
    fi
    rm -f "$STATE_FILE"
}

enable() {
    if [ "$(uname -s)" != Linux ] || [ "$(uname -m)" != x86_64 ]; then
        log "$(uname -s) $(uname -m): no DOIT switch this script can reach"
        record unsupported
        return
    fi
    if ! grep -q -m1 'vendor_id.*GenuineIntel' /proc/cpuinfo; then
        log "not an Intel CPU"
        record unsupported
        return
    fi
    log "CPU: $(grep -m1 'model name' /proc/cpuinfo | cut -d: -f2-), microcode $(grep -m1 microcode /proc/cpuinfo | cut -d: -f2-)"
    if ! grep -m1 '^flags' /proc/cpuinfo | grep -qw arch_capabilities; then
        log "CPU doesn't report IA32_ARCH_CAPABILITIES"
        record unsupported
        return
    fi
    if ! sudo -n true 2>/dev/null; then
        log "no passwordless sudo"
        record unavailable
        return
    fi
    sudo -n modprobe msr 2>/dev/null
    local caps
    if ! caps=$(read_msr 0 "$ARCH_CAPABILITIES"); then
        log "can't read IA32_ARCH_CAPABILITIES"
        record unavailable
        return
    fi
    if [ $(((caps >> 12) & 1)) -ne 1 ]; then
        log "CPU doesn't report DOIT (IA32_ARCH_CAPABILITIES = $(printf '0x%x' "$caps"))"
        record unsupported
        return
    fi

    # Only CPUs whose bit was 0 go in the state file, so disable leaves a bit that was already on alone
    local cpu value failed=0 count=0
    : > "$STATE_FILE"
    for cpu in $(cpus); do
        count=$((count + 1))
        if ! value=$(read_msr "$cpu" "$UARCH_MISC_CTL"); then failed=1; break; fi
        [ $((value & 1)) -eq 1 ] && continue
        echo "$cpu" >> "$STATE_FILE"
        if ! set_doit "$cpu" 1; then failed=1; break; fi
    done
    if [ "$failed" -ne 0 ]; then
        log "couldn't set DOIT on every CPU"
        restore || log "rollback incomplete"
        record unavailable
        return
    fi
    [ -s "$STATE_FILE" ] || rm -f "$STATE_FILE"
    log "DOIT on for all $count CPUs ($( [ -f "$STATE_FILE" ] && wc -l < "$STATE_FILE" || echo 0) changed)"
    record enabled
}

disable() {
    restore || return 1
    log "DOIT restored"
    record restored
}

run() {
    local status line
    line=$(enable) || return 1
    export "$line"
    trap 'disable >/dev/null' EXIT
    trap 'exit 130' INT
    trap 'exit 143' TERM
    "$@"
    status=$?
    trap - EXIT INT TERM
    disable >/dev/null || return 1
    return "$status"
}

case "${1:-}" in
    enable) enable ;;
    disable) disable ;;
    run)
        shift
        [ "${1:-}" = "--" ] && shift
        [ $# -gt 0 ] || { echo "usage: $0 run -- <command...>" >&2; exit 2; }
        run "$@"
        ;;
    *) echo "usage: $0 enable|disable|run -- <command...>" >&2; exit 2 ;;
esac
