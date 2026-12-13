#ifndef _POSIX_C_SOURCE
#define _POSIX_C_SOURCE 200809L
#endif

#include "kiwi_os_signal_guard.h"

#include <errno.h>
#include <fcntl.h>
#include <signal.h>
#include <stdatomic.h>
#include <stdbool.h>
#include <string.h>
#include <unistd.h>

#define KIWI_MAX_PATH_LEN 512
#define KIWI_MAX_EXT_ID_LEN 128
#define KIWI_MAX_STAGE_LEN 96
#define KIWI_ALT_STACK_BYTES (64 * 1024)

static char g_breadcrumb_path[KIWI_MAX_PATH_LEN];
static atomic_int g_installed = 0;
static atomic_int g_in_signal_handler = 0;

/* Active worker context updated atomically via seqlock-style generation counter. */
static atomic_uint_fast32_t g_ctx_seq = 0;
static char g_active_ext_id[KIWI_MAX_EXT_ID_LEN];
static int32_t g_active_generation = 0;
static char g_active_stage[KIWI_MAX_STAGE_LEN];

static unsigned char g_alt_stack_mem[KIWI_ALT_STACK_BYTES];

static const int g_guarded_signals[] = {
    // Do NOT intercept SIGSEGV or SIGBUS inside an Android ART JVM process:
    // ART relies on SIGSEGV for implicit null checks and GC read barriers.
    SIGILL,
    SIGFPE,
    SIGABRT
};

#define KIWI_NUM_SIGNALS (sizeof(g_guarded_signals) / sizeof(g_guarded_signals[0]))

static struct sigaction g_prev_actions[KIWI_NUM_SIGNALS];

static void kiwi_copy_cstr(char* dst, size_t dst_cap, const char* src) {
    if (!dst || dst_cap == 0) return;
    if (!src) {
        dst[0] = '\0';
        return;
    }
    size_t i = 0;
    while (i + 1 < dst_cap && src[i] != '\0') {
        dst[i] = src[i];
        ++i;
    }
    dst[i] = '\0';
}

static size_t kiwi_append_str(char* dst, size_t pos, size_t cap, const char* s) {
    if (!dst || !s || pos >= cap) return pos;
    while (*s && pos + 1 < cap) {
        dst[pos++] = *s++;
    }
    dst[pos] = '\0';
    return pos;
}

static size_t kiwi_append_int64(char* dst, size_t pos, size_t cap, int64_t value) {
    char tmp[32];
    size_t n = 0;
    uint64_t mag = 0;
    if (value < 0) {
        pos = kiwi_append_str(dst, pos, cap, "-");
        mag = (uint64_t)(-(value + 1)) + 1ULL;
    } else {
        mag = (uint64_t)value;
    }
    if (mag == 0) {
        tmp[n++] = '0';
    } else {
        while (mag > 0 && n < sizeof(tmp)) {
            tmp[n++] = (char)('0' + (mag % 10ULL));
            mag /= 10ULL;
        }
    }
    while (n > 0 && pos + 1 < cap) {
        dst[pos++] = tmp[--n];
    }
    if (pos < cap) dst[pos] = '\0';
    return pos;
}

static size_t kiwi_append_hex_ptr(char* dst, size_t pos, size_t cap, uintptr_t ptr) {
    static const char kHex[] = "0123456789abcdef";
    pos = kiwi_append_str(dst, pos, cap, "0x");
    char tmp[2 * sizeof(uintptr_t)];
    size_t n = 0;
    if (ptr == 0) {
        tmp[n++] = '0';
    } else {
        while (ptr > 0 && n < sizeof(tmp)) {
            tmp[n++] = kHex[ptr & 0xFULL];
            ptr >>= 4;
        }
    }
    while (n > 0 && pos + 1 < cap) {
        dst[pos++] = tmp[--n];
    }
    if (pos < cap) dst[pos] = '\0';
    return pos;
}

static const char* kiwi_signal_name(int sig) {
    switch (sig) {
        case SIGSEGV: return "SIGSEGV";
        case SIGBUS:  return "SIGBUS";
        case SIGILL:  return "SIGILL";
        case SIGFPE:  return "SIGFPE";
        case SIGABRT: return "SIGABRT";
        default:      return "SIG_UNKNOWN";
    }
}

static void kiwi_write_all_safe(int fd, const char* buf, size_t len) {
    size_t written = 0;
    while (written < len) {
        ssize_t r = write(fd, buf + written, len - written);
        if (r > 0) {
            written += (size_t)r;
        } else if (r < 0 && errno == EINTR) {
            continue;
        } else {
            break;
        }
    }
}

static void kiwi_signal_handler(int sig, siginfo_t* info, void* uctx) {
    int expected = 0;
    if (atomic_compare_exchange_strong(&g_in_signal_handler, &expected, 1)) {
        if (g_breadcrumb_path[0] != '\0') {
            char payload[512];
            size_t pos = 0;
            payload[0] = '\0';

            pos = kiwi_append_str(payload, pos, sizeof(payload), "signal=");
            pos = kiwi_append_str(payload, pos, sizeof(payload), kiwi_signal_name(sig));
            pos = kiwi_append_str(payload, pos, sizeof(payload), "|signo=");
            pos = kiwi_append_int64(payload, pos, sizeof(payload), (int64_t)sig);
            pos = kiwi_append_str(payload, pos, sizeof(payload), "|pid=");
            pos = kiwi_append_int64(payload, pos, sizeof(payload), (int64_t)getpid());
            pos = kiwi_append_str(payload, pos, sizeof(payload), "|ext=");
            pos = kiwi_append_str(payload, pos, sizeof(payload),
                                  g_active_ext_id[0] ? g_active_ext_id : "none");
            pos = kiwi_append_str(payload, pos, sizeof(payload), "|gen=");
            pos = kiwi_append_int64(payload, pos, sizeof(payload), (int64_t)g_active_generation);
            pos = kiwi_append_str(payload, pos, sizeof(payload), "|stage=");
            pos = kiwi_append_str(payload, pos, sizeof(payload),
                                  g_active_stage[0] ? g_active_stage : "idle");
            if (info) {
                pos = kiwi_append_str(payload, pos, sizeof(payload), "|code=");
                pos = kiwi_append_int64(payload, pos, sizeof(payload), (int64_t)info->si_code);
                pos = kiwi_append_str(payload, pos, sizeof(payload), "|addr=");
                pos = kiwi_append_hex_ptr(payload, pos, sizeof(payload), (uintptr_t)info->si_addr);
            }
            pos = kiwi_append_str(payload, pos, sizeof(payload), "\n");

            int fd = open(g_breadcrumb_path, O_WRONLY | O_CREAT | O_TRUNC | O_CLOEXEC, 0600);
            if (fd >= 0) {
                kiwi_write_all_safe(fd, payload, pos);
                close(fd);
            }
        }
    }

    /* Chain to the previous handler (e.g. ART / debuggerd) or re-raise default. */
    for (size_t i = 0; i < KIWI_NUM_SIGNALS; ++i) {
        if (g_guarded_signals[i] == sig) {
            struct sigaction prev = g_prev_actions[i];
            sigaction(sig, &prev, NULL);
            if ((prev.sa_flags & SA_SIGINFO) && prev.sa_sigaction != NULL) {
                prev.sa_sigaction(sig, info, uctx);
                return;
            }
            if (prev.sa_handler != SIG_DFL && prev.sa_handler != SIG_IGN && prev.sa_handler != NULL) {
                prev.sa_handler(sig);
                return;
            }
            break;
        }
    }

    signal(sig, SIG_DFL);
    raise(sig);
}

int kiwi_signal_guard_install(const char* breadcrumb_file_path) {
    if (breadcrumb_file_path && breadcrumb_file_path[0] != '\0') {
        kiwi_copy_cstr(g_breadcrumb_path, sizeof(g_breadcrumb_path), breadcrumb_file_path);
    }

    int expected = 0;
    if (!atomic_compare_exchange_strong(&g_installed, &expected, 1)) {
        return 1;
    }

    stack_t ss;
    memset(&ss, 0, sizeof(ss));
    ss.ss_sp = g_alt_stack_mem;
    ss.ss_size = sizeof(g_alt_stack_mem);
    ss.ss_flags = 0;
    (void)sigaltstack(&ss, NULL);

    struct sigaction sa;
    memset(&sa, 0, sizeof(sa));
    sa.sa_sigaction = kiwi_signal_handler;
    sigemptyset(&sa.sa_mask);
    sa.sa_flags = SA_SIGINFO | SA_ONSTACK;

    for (size_t i = 0; i < KIWI_NUM_SIGNALS; ++i) {
        sigaction(g_guarded_signals[i], &sa, &g_prev_actions[i]);
    }
    return 1;
}

void kiwi_signal_guard_set_context(const char* extension_id,
                                   int32_t generation_id,
                                   const char* stage) {
    atomic_fetch_add_explicit(&g_ctx_seq, 1, memory_order_acq_rel);
    kiwi_copy_cstr(g_active_ext_id, sizeof(g_active_ext_id), extension_id ? extension_id : "");
    g_active_generation = generation_id;
    kiwi_copy_cstr(g_active_stage, sizeof(g_active_stage), stage ? stage : "");
    atomic_fetch_add_explicit(&g_ctx_seq, 1, memory_order_release);
}

void kiwi_signal_guard_clear_context(void) {
    kiwi_signal_guard_set_context("", 0, "idle");
}

size_t kiwi_signal_guard_read_last_breadcrumb(char* out_buffer, size_t out_capacity) {
    if (!out_buffer || out_capacity == 0) return 0;
    out_buffer[0] = '\0';
    if (g_breadcrumb_path[0] == '\0') return 0;

    int fd = open(g_breadcrumb_path, O_RDONLY | O_CLOEXEC);
    if (fd < 0) return 0;

    size_t total = 0;
    while (total + 1 < out_capacity) {
        ssize_t n = read(fd, out_buffer + total, out_capacity - 1 - total);
        if (n > 0) {
            total += (size_t)n;
        } else if (n < 0 && errno == EINTR) {
            continue;
        } else {
            break;
        }
    }
    close(fd);
    out_buffer[total] = '\0';
    return total;
}

int kiwi_signal_guard_clear_breadcrumb_file(void) {
    if (g_breadcrumb_path[0] == '\0') return 0;
    return unlink(g_breadcrumb_path) == 0 ? 1 : 0;
}

int kiwi_signal_guard_is_installed(void) {
    return atomic_load(&g_installed) != 0 ? 1 : 0;
}
