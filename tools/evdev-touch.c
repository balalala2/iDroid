// SPDX-License-Identifier: GPL-3.0-or-later
//
// Direct kernel evdev multi-touch grabber for rooted Xiaomi 18 Pro Max (iDroid).
// Calls EVIOCGRAB on Xiaomi_Touch_Input_0 so Android SystemUI / StatusBar / NavBar
// receive 0 touch pixels while iDroid is in foreground. Simultaneously watches
// gpio-keys for Vol+ (0x0073) + Xiaomi AI (0x02b1) pressed together to release
// EVIOCGRAB and exit cleanly back to Android.

#define _GNU_SOURCE
#include <dirent.h>
#include <errno.h>
#include <fcntl.h>
#include <linux/input.h>
#include <poll.h>
#include <signal.h>
#include <stdint.h>
#include <stdio.h>
#include <stdlib.h>
#include <string.h>
#include <sys/ioctl.h>
#include <time.h>
#include <unistd.h>

static int64_t mono_ns(void) {
    struct timespec ts;
    clock_gettime(CLOCK_MONOTONIC, &ts);
    return (int64_t)ts.tv_sec * 1000000000LL + ts.tv_nsec;
}

#define MAX_SLOTS 10
#define KEY_XIAOMI_AI 0x02b1  // KEY_MACRO_RECORD_STOP on Xiaomi 18 Pro Max gpio-keys

static volatile sig_atomic_t g_stop = 0;

static void on_sig(int sig) {
    (void)sig;
    g_stop = 1;
}

static int has_bit(const unsigned long *arr, int bit) {
    return (arr[bit / (8 * sizeof(unsigned long))] >> (bit % (8 * sizeof(unsigned long)))) & 1;
}

static int find_touch_device(char *out_path, size_t cap, struct input_absinfo *ax, struct input_absinfo *ay) {
    DIR *d = opendir("/dev/input");
    if (!d) return -1;
    struct dirent *de;
    int best_fd = -1;
    while ((de = readdir(d)) != NULL) {
        if (strncmp(de->d_name, "event", 5) != 0) continue;
        char path[64];
        snprintf(path, sizeof(path), "/dev/input/%s", de->d_name);
        int fd = open(path, O_RDONLY | O_NONBLOCK | O_CLOEXEC);
        if (fd < 0) continue;
        char name[128] = {0};
        ioctl(fd, EVIOCGNAME(sizeof(name) - 1), name);
        unsigned long absbits[(ABS_MAX + 8 * sizeof(unsigned long)) / (8 * sizeof(unsigned long))] = {0};
        unsigned long propbits[(INPUT_PROP_MAX + 8 * sizeof(unsigned long)) / (8 * sizeof(unsigned long))] = {0};
        ioctl(fd, EVIOCGBIT(EV_ABS, sizeof(absbits)), absbits);
        ioctl(fd, EVIOCGPROP(sizeof(propbits)), propbits);
        if (has_bit(absbits, ABS_MT_POSITION_X) && has_bit(absbits, ABS_MT_POSITION_Y) &&
            has_bit(propbits, INPUT_PROP_DIRECT)) {
            struct input_absinfo ix = {0}, iy = {0};
            if (ioctl(fd, EVIOCGABS(ABS_MT_POSITION_X), &ix) == 0 &&
                ioctl(fd, EVIOCGABS(ABS_MT_POSITION_Y), &iy) == 0 &&
                ix.maximum > ix.minimum && iy.maximum > iy.minimum) {
                int is_primary = (strstr(name, "Xiaomi_Touch_Input_0") != NULL);
                if (best_fd < 0 || is_primary) {
                    if (best_fd >= 0) close(best_fd);
                    best_fd = fd;
                    *ax = ix;
                    *ay = iy;
                    snprintf(out_path, cap, "%s", path);
                    if (is_primary) break;
                    continue;
                }
            }
        }
        close(fd);
    }
    closedir(d);
    return best_fd;
}

static int find_keys_device(char *out_path, size_t cap) {
    DIR *d = opendir("/dev/input");
    if (!d) return -1;
    struct dirent *de;
    while ((de = readdir(d)) != NULL) {
        if (strncmp(de->d_name, "event", 5) != 0) continue;
        char path[64];
        snprintf(path, sizeof(path), "/dev/input/%s", de->d_name);
        int fd = open(path, O_RDONLY | O_NONBLOCK | O_CLOEXEC);
        if (fd < 0) continue;
        unsigned long keybits[(KEY_MAX + 8 * sizeof(unsigned long)) / (8 * sizeof(unsigned long))] = {0};
        ioctl(fd, EVIOCGBIT(EV_KEY, sizeof(keybits)), keybits);
        if (has_bit(keybits, KEY_VOLUMEUP) && has_bit(keybits, KEY_XIAOMI_AI)) {
            snprintf(out_path, cap, "%s", path);
            closedir(d);
            return fd;
        }
        close(fd);
    }
    closedir(d);
    return -1;
}

struct slot_state {
    int active;
    int was_active;
    int dirty;
    int x;
    int y;
    int64_t last_move_ns;
};

int main(void) {
    signal(SIGTERM, on_sig);
    signal(SIGINT, on_sig);
    signal(SIGHUP, on_sig);
    signal(SIGPIPE, on_sig);

    char touch_path[64] = {0}, keys_path[64] = {0};
    struct input_absinfo ax = {0}, ay = {0};
    int tfd = find_touch_device(touch_path, sizeof(touch_path), &ax, &ay);
    if (tfd < 0) {
        fprintf(stderr, "evdev-touch: no touchscreen found\n");
        return 2;
    }
    int kfd = find_keys_device(keys_path, sizeof(keys_path));
    if (ioctl(tfd, EVIOCGRAB, 1) < 0) {
        fprintf(stderr, "evdev-touch: EVIOCGRAB(%s) failed: %s\n", touch_path, strerror(errno));
        close(tfd);
        if (kfd >= 0) close(kfd);
        return 3;
    }

    setvbuf(stdout, NULL, _IOLBF, 0);
    printf("READY %s %d %d %s\n", touch_path, ax.maximum - ax.minimum, ay.maximum - ay.minimum,
           kfd >= 0 ? keys_path : "none");

    struct slot_state slots[MAX_SLOTS];
    memset(slots, 0, sizeof(slots));
    int cur_slot = 0;
    int vol_up = 0, ai_btn = 0;
    const double span_x = (double)(ax.maximum - ax.minimum);
    const double span_y = (double)(ay.maximum - ay.minimum);

    struct pollfd pfds[3];
    pfds[0].fd = tfd;
    pfds[0].events = POLLIN;
    pfds[1].fd = kfd;
    pfds[1].events = (kfd >= 0) ? POLLIN : 0;
    pfds[2].fd = STDOUT_FILENO;
    pfds[2].events = 0;  // detects POLLERR / POLLHUP when Java parent closes pipe

    while (!g_stop) {
        int r = poll(pfds, 3, 250);
        if (r < 0) {
            if (errno == EINTR) continue;
            break;
        }
        if (pfds[2].revents & (POLLERR | POLLHUP)) break;

        if (kfd >= 0 && (pfds[1].revents & POLLIN)) {
            struct input_event ev[16];
            ssize_t n = read(kfd, ev, sizeof(ev));
            for (ssize_t i = 0; i + (ssize_t)sizeof(struct input_event) <= n; i += sizeof(struct input_event)) {
                struct input_event *e = (struct input_event *)((char *)ev + i);
                if (e->type == EV_KEY) {
                    if (e->code == KEY_VOLUMEUP) vol_up = (e->value != 0);
                    else if (e->code == KEY_XIAOMI_AI) ai_btn = (e->value != 0);
                    if (vol_up && ai_btn) {
                        ioctl(tfd, EVIOCGRAB, 0);
                        close(tfd);
                        tfd = -1;
                        printf("EXIT\n");
                        fflush(stdout);
                        if (kfd >= 0) close(kfd);
                        return 0;
                    }
                }
            }
        }

        if (pfds[0].revents & POLLIN) {
            struct input_event ev[64];
            ssize_t n = read(tfd, ev, sizeof(ev));
            for (ssize_t i = 0; i + (ssize_t)sizeof(struct input_event) <= n; i += sizeof(struct input_event)) {
                struct input_event *e = (struct input_event *)((char *)ev + i);
                if (e->type == EV_ABS) {
                    if (e->code == ABS_MT_SLOT) {
                        cur_slot = e->value;
                        if (cur_slot < 0) cur_slot = 0;
                        if (cur_slot >= MAX_SLOTS) cur_slot = MAX_SLOTS - 1;
                    } else if (e->code == ABS_MT_TRACKING_ID) {
                        if (e->value >= 0) {
                            slots[cur_slot].active = 1;
                            slots[cur_slot].dirty = 1;
                        } else {
                            slots[cur_slot].active = 0;
                            slots[cur_slot].dirty = 1;
                        }
                    } else if (e->code == ABS_MT_POSITION_X) {
                        slots[cur_slot].x = e->value;
                        slots[cur_slot].dirty = 1;
                    } else if (e->code == ABS_MT_POSITION_Y) {
                        slots[cur_slot].y = e->value;
                        slots[cur_slot].dirty = 1;
                    }
                } else if (e->type == EV_SYN && e->code == SYN_REPORT) {
                    int64_t now = mono_ns();
                    int emitted = 0;
                    for (int s = 0; s < MAX_SLOTS; s++) {
                        if (!slots[s].dirty) continue;
                        int phase = -1;
                        if (slots[s].active && !slots[s].was_active) {
                            phase = 0;  // DOWN (always immediate)
                        } else if (slots[s].active && slots[s].was_active) {
                            // Coalesce MOVE to 120Hz (~8ms) so 240-480Hz Xiaomi touch sampling
                            // does not flood ikernel/backboardd HID queue.
                            if (now - slots[s].last_move_ns < 8000000LL) continue;
                            phase = 1;  // MOVE
                            slots[s].last_move_ns = now;
                        } else if (!slots[s].active && slots[s].was_active) {
                            phase = 2;  // UP (always immediate)
                        }
                        slots[s].dirty = 0;
                        slots[s].was_active = slots[s].active;
                        if (phase >= 0) {
                            double nx = (slots[s].x - ax.minimum) / span_x;
                            double ny = (slots[s].y - ay.minimum) / span_y;
                            if (nx < 0.0) nx = 0.0; else if (nx > 1.0) nx = 1.0;
                            if (ny < 0.0) ny = 0.0; else if (ny > 1.0) ny = 1.0;
                            printf("T %d %d %.5f %.5f\n", s, phase, nx, ny);
                            emitted = 1;
                        }
                    }
                    if (emitted) fflush(stdout);
                }
            }
        }
    }

    if (tfd >= 0) {
        ioctl(tfd, EVIOCGRAB, 0);
        close(tfd);
    }
    if (kfd >= 0) close(kfd);
    return 0;
}
