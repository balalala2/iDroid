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

echo "[iDroid-X18PM] Shielding & boosting libgpuhost.so (OOM -900, renice -10, cpu3-7 f8)..."
for pid in $(pidof libgpuhost.so 2>/dev/null || true); do
    echo -900 > "/proc/$pid/oom_score_adj" 2>/dev/null || true
    renice -n -10 -p "$pid" >/dev/null 2>&1 || true
    [ -d /sys/devices/system/cpu/cpu7 ] && taskset -p f8 "$pid" >/dev/null 2>&1 || true
done

echo "[iDroid-X18PM] Spreading libikernel.so across all 8 cores (ff) to prevent policy6 thermal cap..."
if [ -d /sys/devices/system/cpu/cpu7 ]; then
    for pid in $(pidof libikernel.so 2>/dev/null || true); do
        taskset -p ff "$pid" >/dev/null 2>&1 || true
    done
fi

KGSL="/sys/class/kgsl/kgsl-3d0"
if [ -d "$KGSL" ]; then
    echo "[iDroid-X18PM] Tuning Adreno 850 KGSL (preserving thermal throttling)..."
    [ -w /sys/module/adreno_idler/parameters/adreno_idler_active ] && echo 0 > /sys/module/adreno_idler/parameters/adreno_idler_active 2>/dev/null || true
    [ -w "$KGSL/bus_split" ] && echo 0 > "$KGSL/bus_split" 2>/dev/null || true
    [ -w "$KGSL/throttling" ] && echo 1 > "$KGSL/throttling" 2>/dev/null || true
fi

echo "[iDroid-X18PM] Done."
