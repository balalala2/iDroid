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
    static final String PREF_GESTURE_LOCK = "root_gesture_lock";
    private static volatile java.lang.Process lockWatcher;

    private RootTuner() { }

    static boolean enabled(Context c) {
        return c.getSharedPreferences("panel", Context.MODE_PRIVATE).getBoolean(PREF_ENABLED, true);
    }

    static void setEnabled(Context c, boolean on) {
        c.getSharedPreferences("panel", Context.MODE_PRIVATE).edit().putBoolean(PREF_ENABLED, on).apply();
    }

    static boolean gestureLockEnabled(Context c) {
        return c.getSharedPreferences("panel", Context.MODE_PRIVATE).getBoolean(PREF_GESTURE_LOCK, false);
    }

    static void setGestureLockEnabled(Context c, boolean on) {
        c.getSharedPreferences("panel", Context.MODE_PRIVATE).edit().putBoolean(PREF_GESTURE_LOCK, on).apply();
        if (!on) exitGestureLock(c);
    }

    /**
     * Lock Android system gestures (Home swipe, Recents, Edge Back, Status Bar pull-down) via
     * Android Lock Task Mode (`am task lock <taskId>`) + hide HyperOS gesture line, and listen
     * on `/dev/input/event0` (gpio-keys) for `Vol+ + Xiaomi AI (KEY_MACRO_RECORD_STO)` pressed
     * together as a dedicated zero-flicker exit back to Android Home.
     */
    static synchronized void enterGestureLock(android.app.Activity activity) {
        if (activity == null || !enabled(activity) || !gestureLockEnabled(activity)) return;
        final int taskId = activity.getTaskId();
        if (taskId <= 0) return;
        java.lang.Process existing = lockWatcher;
        if (existing != null && existing.isAlive()) {
            // Re-assert lock task in case user returned to iDroid after unlocking.
            Thread t = new Thread(() -> runSu(
                    "am task lock " + taskId + " 2>/dev/null; " +
                    "settings put global hide_gesture_line 1 2>/dev/null; true", "reassertLock"),
                    "idroid-lock-reassert");
            t.setDaemon(true);
            t.start();
            return;
        }
        Thread t = new Thread(() -> {
            String script =
                    "am task lock " + taskId + " 2>/dev/null; " +
                    "settings put global hide_gesture_line 1 2>/dev/null; " +
                    "v=0; a=0; " +
                    "getevent -l /dev/input/event0 2>/dev/null | while read -r type code val; do " +
                    "  case \"$code:$val\" in " +
                    "    KEY_VOLUMEUP:DOWN) v=1 ;; " +
                    "    KEY_VOLUMEUP:UP) v=0 ;; " +
                    "    KEY_MACRO_RECORD_STO:DOWN) a=1 ;; " +
                    "    KEY_MACRO_RECORD_STO:UP) a=0 ;; " +
                    "  esac; " +
                    "  if [ \"$v\" = \"1\" ] && [ \"$a\" = \"1\" ]; then " +
                    "    am task lock stop 2>/dev/null; " +
                    "    settings put global hide_gesture_line 0 2>/dev/null; " +
                    "    input keyevent KEYCODE_HOME 2>/dev/null; " +
                    "    break; " +
                    "  fi; " +
                    "done";
            try {
                java.lang.Process p = new ProcessBuilder("su", "-c", script)
                        .redirectErrorStream(true)
                        .start();
                lockWatcher = p;
                Log.i(TAG, "enterGestureLock: locked task " + taskId + " (Vol+ + Xiaomi AI to exit)");
                p.waitFor();
            } catch (IOException e) {
                Log.i(TAG, "enterGestureLock: su unavailable");
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
            } finally {
                lockWatcher = null;
            }
        }, "idroid-gesture-lock");
        t.setDaemon(true);
        t.start();
    }

    /** Release Lock Task Mode, restore HyperOS gesture line, and stop the hardware key watcher. */
    static synchronized void exitGestureLock(Context c) {
        java.lang.Process existing = lockWatcher;
        lockWatcher = null;
        if (existing != null) existing.destroyForcibly();
        Thread t = new Thread(() -> runSu(
                "am task lock stop 2>/dev/null; " +
                "settings put global hide_gesture_line 0 2>/dev/null; true", "exitGestureLock"),
                "idroid-gesture-unlock");
        t.setDaemon(true);
        t.start();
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
                    // 2. Shield app and gpu-host from LMKD (avoid pinning all 180+ background iOS daemons at -900).
                    "echo -900 > /proc/" + appPid + "/oom_score_adj 2>/dev/null; " +
                    "for p in $(pidof libgpuhost.so 2>/dev/null); do " +
                    "  echo -900 > /proc/$p/oom_score_adj 2>/dev/null; " +
                    "  renice -n -10 -p $p >/dev/null 2>&1; " +
                    "  if [ -d /sys/devices/system/cpu/cpu7 ]; then taskset -p f8 $p >/dev/null 2>&1; fi; " +
                    "done; " +
                    // 3. Keep all libikernel.so (180+ iOS processes) spread across all 8 cores (0xff) so SM8975
                    //    Prime cores (policy6) don't overheat and thermal-cap to 1.72 GHz.
                    "if [ -d /sys/devices/system/cpu/cpu7 ]; then " +
                    "  for p in $(pidof libikernel.so 2>/dev/null); do " +
                    "    taskset -p ff $p >/dev/null 2>&1; " +
                    "  done; " +
                    "fi; " +
                    // 4. Switch Xiaomi HyperOS thermal_message to Game/Performance profile (sconfig=10)
                    //    which unlocks Adreno 850 max_gpuclk from 578 MHz to 1025+ MHz while keeping HW safety,
                    //    and raise KGSL default_pwrlevel to 9 (801 MHz) for sub-8ms 120Hz frame times.
                    "[ -w /sys/class/thermal/thermal_message/sconfig ] && echo 10 > /sys/class/thermal/thermal_message/sconfig 2>/dev/null; " +
                    "KGSL=/sys/class/kgsl/kgsl-3d0; " +
                    "if [ -d \"$KGSL\" ]; then " +
                    "  [ -w /sys/module/adreno_idler/parameters/adreno_idler_active ] && echo 0 > /sys/module/adreno_idler/parameters/adreno_idler_active 2>/dev/null; " +
                    "  [ -w \"$KGSL/min_pwrlevel\" ] && echo 15 > \"$KGSL/min_pwrlevel\" 2>/dev/null; " +
                    "  [ -w \"$KGSL/default_pwrlevel\" ] && echo 9 > \"$KGSL/default_pwrlevel\" 2>/dev/null; " +
                    "  [ -w \"$KGSL/bus_split\" ] && echo 0 > \"$KGSL/bus_split\" 2>/dev/null; " +
                    "fi; " +
                    // 5. Lower vm.swappiness to 20 (saving original) so hot iOS SpringBoard/dyld pages stay in physical RAM.
                    "if [ -w /proc/sys/vm/swappiness ]; then " +
                    "  [ ! -f /data/local/tmp/.idroid_swappiness ] && cat /proc/sys/vm/swappiness > /data/local/tmp/.idroid_swappiness 2>/dev/null; " +
                    "  echo 20 > /proc/sys/vm/swappiness 2>/dev/null; " +
                    "fi; " +
                    // 6. Ensure package is exempted from App Standby / Doze battery restrictions.
                    "dumpsys deviceidle whitelist +" + pkg + " >/dev/null 2>&1; " +
                    "true";
            runSu(script, "applyOnBoot");
        }, "idroid-root-tuner");
        t.setDaemon(true);
        t.start();
    }

    /** Restore stock HyperOS thermal profile, gesture lock, and Adreno KGSL knobs when iDroid stops. */
    static void restoreOnStop(Context c) {
        exitGestureLock(c);
        if (!enabled(c)) return;
        Thread t = new Thread(() -> {
            String script =
                    "[ -w /sys/class/thermal/thermal_message/sconfig ] && echo 0 > /sys/class/thermal/thermal_message/sconfig 2>/dev/null; " +
                    "KGSL=/sys/class/kgsl/kgsl-3d0; " +
                    "if [ -d \"$KGSL\" ]; then " +
                    "  [ -w /sys/module/adreno_idler/parameters/adreno_idler_active ] && echo 1 > /sys/module/adreno_idler/parameters/adreno_idler_active 2>/dev/null; " +
                    "  [ -w \"$KGSL/min_pwrlevel\" ] && echo 25 > \"$KGSL/min_pwrlevel\" 2>/dev/null; " +
                    "  [ -w \"$KGSL/default_pwrlevel\" ] && echo 22 > \"$KGSL/default_pwrlevel\" 2>/dev/null; " +
                    "  [ -w \"$KGSL/bus_split\" ] && echo 1 > \"$KGSL/bus_split\" 2>/dev/null; " +
                    "fi; " +
                    "if [ -f /data/local/tmp/.idroid_swappiness ] && [ -w /proc/sys/vm/swappiness ]; then " +
                    "  cat /data/local/tmp/.idroid_swappiness > /proc/sys/vm/swappiness 2>/dev/null; " +
                    "  rm -f /data/local/tmp/.idroid_swappiness; " +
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
