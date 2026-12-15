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
        return c.getSharedPreferences("panel", Context.MODE_PRIVATE).getBoolean(PREF_GESTURE_LOCK, true);
    }

    static void setGestureLockEnabled(Context c, boolean on) {
        c.getSharedPreferences("panel", Context.MODE_PRIVATE).edit().putBoolean(PREF_GESTURE_LOCK, on).apply();
        if (!on) stopDirectTouch();
    }

    /**
     * Kernel-level Direct Touch Takeover (EVIOCGRAB on Xiaomi_Touch_Input_0):
     * Launches native `libevdevtouch.so` as root, grabbing the hardware touchscreen so Android
     * SystemUI / StatusBar / NavBar / EdgeBack receive 0 touch pixels while iDroid has focus.
     * Raw multi-touch events go straight into `PanelLink.touch(...)`.
     * Pressing `Vol+ + Xiaomi AI` together releases EVIOCGRAB immediately and exits to Android Home.
     * Kernel failsafe: closing/killing the process releases EVIOCGRAB automatically in 0 us.
     */
    static synchronized void startDirectTouch(android.app.Activity activity, PanelLink link) {
        if (activity == null || link == null || !enabled(activity) || !gestureLockEnabled(activity)) return;
        stopDirectTouch();
        final java.io.File bin = new java.io.File(activity.getApplicationInfo().nativeLibraryDir, "libevdevtouch.so");
        if (!bin.exists()) {
            Log.w(TAG, "startDirectTouch: libevdevtouch.so missing");
            return;
        }
        Thread t = new Thread(() -> {
            java.lang.Process p = null;
            try {
                p = new ProcessBuilder("su", "-c", bin.getPath())
                        .redirectErrorStream(false)
                        .start();
                synchronized (RootTuner.class) {
                    lockWatcher = p;
                }
                java.io.BufferedReader br = new java.io.BufferedReader(
                        new java.io.InputStreamReader(p.getInputStream(), java.nio.charset.StandardCharsets.UTF_8));
                String line;
                while ((line = br.readLine()) != null) {
                    if (line.startsWith("T ")) {
                        // Format: T <slot> <phase> <nx> <ny>
                        int s1 = line.indexOf(' ', 2);
                        int s2 = s1 > 0 ? line.indexOf(' ', s1 + 1) : -1;
                        int s3 = s2 > 0 ? line.indexOf(' ', s2 + 1) : -1;
                        if (s3 > 0) {
                            int slot = Integer.parseInt(line.substring(2, s1));
                            int phase = Integer.parseInt(line.substring(s1 + 1, s2));
                            float nx = Float.parseFloat(line.substring(s2 + 1, s3));
                            float ny = Float.parseFloat(line.substring(s3 + 1));
                            link.touch(System.nanoTime(), slot, phase, nx, ny, false);
                        }
                    } else if (line.equals("EXIT")) {
                        Log.i(TAG, "DirectTouch: Vol+ + Xiaomi AI pressed, returning to Android Home");
                        activity.runOnUiThread(() -> activity.moveTaskToBack(true));
                        break;
                    } else if (line.startsWith("READY ")) {
                        Log.i(TAG, "DirectTouch active: " + line);
                    }
                }
            } catch (IOException | NumberFormatException e) {
                Log.i(TAG, "DirectTouch ended: " + e.getMessage());
            } finally {
                synchronized (RootTuner.class) {
                    if (lockWatcher == p) lockWatcher = null;
                }
                if (p != null) p.destroyForcibly();
            }
        }, "idroid-evdev-touch");
        t.setDaemon(true);
        t.start();
    }

    /** Immediately stop libevdevtouch.so so the Linux kernel releases EVIOCGRAB back to Android. */
    static synchronized void stopDirectTouch() {
        java.lang.Process existing = lockWatcher;
        lockWatcher = null;
        if (existing != null) existing.destroyForcibly();
    }

    static void enterGestureLock(android.app.Activity activity) { /* replaced by startDirectTouch */ }
    static void exitGestureLock(Context c) { stopDirectTouch(); }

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
