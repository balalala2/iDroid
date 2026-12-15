#!/system/bin/sh
# Standalone Root Tuning script for Xiaomi 18 Pro Max (SM8975 / Adreno 850 / Android 17)
# Can be invoked manually via KernelSU / Magisk / Termux (`su -c sh xiaomi18pm-root-tune.sh`)

set -eu

PKG="${1:-dev.idroid.panel}"

echo "[iDroid-X18PM] Unlocking Android 17 phantom process limit..."
device_config set_sync_disabled_for_tests persistent 2>/dev/null || true
device_config put activity_manager max_phantom_processes 2147483647 2>/dev/null || true
settings put global settings_enable_monitor_phantom_procs false 2>/dev/null || true
dumpsys deviceidle whitelist +"$PKG" >/dev/null 2>&1 || true

echo "[iDroid-X18PM] Applying LMKD shield (-900) & Oryon high-perf affinity (cpu3-7)..."
for proc in "$PKG" libikernel.so libgpuhost.so; do
    for pid in $(pidof "$proc" 2>/dev/null || true); do
        echo -900 > "/proc/$pid/oom_score_adj" 2>/dev/null || true
        if [ "$proc" != "$PKG" ] && [ -d /sys/devices/system/cpu/cpu7 ]; then
            taskset -p f8 "$pid" >/dev/null 2>&1 || true
        fi
    done
done

KGSL="/sys/class/kgsl/kgsl-3d0"
if [ -d "$KGSL" ]; then
    echo "[iDroid-X18PM] Tuning Adreno 850 KGSL responsiveness..."
    [ -w /sys/module/adreno_idler/parameters/adreno_idler_active ] && echo 0 > /sys/module/adreno_idler/parameters/adreno_idler_active 2>/dev/null || true
    [ -w "$KGSL/bus_split" ] && echo 0 > "$KGSL/bus_split" 2>/dev/null || true
    [ -w "$KGSL/throttling" ] && echo 0 > "$KGSL/throttling" 2>/dev/null || true
fi

echo "[iDroid-X18PM] Done."
