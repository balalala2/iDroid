// SPDX-License-Identifier: GPL-3.0-or-later

package dev.idroid.panel;

import android.content.Context;
import android.os.Process;
import android.util.Log;

import java.io.IOException;
import java.util.concurrent.TimeUnit;

/**
 * Optional root-level performance tuning for Xiaomi 18 Pro Max (Snapdragon 8 Elite Extreme Gen 6 /
 * SM8975, Adreno 850, Android 17, KernelSU / Magisk). Runs asynchronously via `su -c` and fails
 * cleanly without affecting boot when root is absent or denied.
 */
final class RootTuner {
    private static final String TAG = "iDroid-RootTuner";
    static final String PREF_ENABLED = "root_tuning_enabled";

    private RootTuner() { }

    static boolean enabled(Context c) {
        return c.getSharedPreferences("panel", Context.MODE_PRIVATE).getBoolean(PREF_ENABLED, true);
    }

    static void setEnabled(Context c, boolean on) {
        c.getSharedPreferences("panel", Context.MODE_PRIVATE).edit().putBoolean(PREF_ENABLED, on).apply();
    }

    /** Apply SM8975 / Adreno 850 & Android 17 LMKD/phantom-process tuning asynchronously on boot. */
    static void applyOnBoot(Context c) {
        if (!enabled(c)) return;
        final int appPid = Process.myPid();
        final String pkg = c.getPackageName();
        Thread t = new Thread(() -> {
            String script =
                    // 1. Unlock Android 17 phantom process limit so iOS's 100+ launchd children are never killed.
                    "device_config set_sync_disabled_for_tests persistent 2>/dev/null; " +
                    "device_config put activity_manager max_phantom_processes 2147483647 2>/dev/null; " +
                    "settings put global settings_enable_monitor_phantom_procs false 2>/dev/null; " +
                    // 2. Shield app, ikernel, and gpu-host from LMKD.
                    "echo -900 > /proc/" + appPid + "/oom_score_adj 2>/dev/null; " +
                    "for p in $(pidof libikernel.so libgpuhost.so 2>/dev/null); do " +
                    "  echo -900 > /proc/$p/oom_score_adj 2>/dev/null; " +
                    "done; " +
                    // 3. Pin gpu-host and ikernel to Oryon high-perf/prime cores (cpu3-7 on 8-core SM8975: mask 0xf8).
                    "if [ -d /sys/devices/system/cpu/cpu7 ]; then " +
                    "  for p in $(pidof libgpuhost.so libikernel.so 2>/dev/null); do " +
                    "    taskset -p f8 $p >/dev/null 2>&1; " +
                    "  done; " +
                    "fi; " +
                    // 4. Keep Adreno 850 responsive while iDroid is active (only touch nodes that exist).
                    "KGSL=/sys/class/kgsl/kgsl-3d0; " +
                    "if [ -d \"$KGSL\" ]; then " +
                    "  [ -w /sys/module/adreno_idler/parameters/adreno_idler_active ] && echo 0 > /sys/module/adreno_idler/parameters/adreno_idler_active 2>/dev/null; " +
                    "  [ -w \"$KGSL/bus_split\" ] && echo 0 > \"$KGSL/bus_split\" 2>/dev/null; " +
                    "  [ -w \"$KGSL/throttling\" ] && echo 0 > \"$KGSL/throttling\" 2>/dev/null; " +
                    "fi; " +
                    // 5. Ensure package is exempted from App Standby / Doze battery restrictions.
                    "dumpsys deviceidle whitelist +" + pkg + " >/dev/null 2>&1; " +
                    "true";
            runSu(script, "applyOnBoot");
        }, "idroid-root-tuner");
        t.setDaemon(true);
        t.start();
    }

    /** Restore conservative Adreno KGSL knobs when iDroid stops. */
    static void restoreOnStop(Context c) {
        if (!enabled(c)) return;
        Thread t = new Thread(() -> {
            String script =
                    "KGSL=/sys/class/kgsl/kgsl-3d0; " +
                    "if [ -d \"$KGSL\" ]; then " +
                    "  [ -w /sys/module/adreno_idler/parameters/adreno_idler_active ] && echo 1 > /sys/module/adreno_idler/parameters/adreno_idler_active 2>/dev/null; " +
                    "  [ -w \"$KGSL/bus_split\" ] && echo 1 > \"$KGSL/bus_split\" 2>/dev/null; " +
                    "  [ -w \"$KGSL/throttling\" ] && echo 1 > \"$KGSL/throttling\" 2>/dev/null; " +
                    "fi; true";
            runSu(script, "restoreOnStop");
        }, "idroid-root-restore");
        t.setDaemon(true);
        t.start();
    }

    private static void runSu(String script, String action) {
        try {
            java.lang.Process p = new ProcessBuilder("su", "-c", script)
                    .redirectErrorStream(true)
                    .start();
            if (!p.waitFor(8, TimeUnit.SECONDS)) {
                p.destroyForcibly();
                Log.w(TAG, action + ": su timed out");
            } else if (p.exitValue() != 0) {
                Log.i(TAG, action + ": root unavailable or denied (exit " + p.exitValue() + ")");
            } else {
                Log.i(TAG, action + ": applied SM8975/Adreno 850 root tuning");
            }
        } catch (IOException e) {
            Log.i(TAG, action + ": su not found (running non-root)");
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }
    }
}
