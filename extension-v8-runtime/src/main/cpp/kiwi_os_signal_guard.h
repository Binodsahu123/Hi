#ifndef KIWI_OS_SIGNAL_GUARD_H
#define KIWI_OS_SIGNAL_GUARD_H

#include <stddef.h>
#include <stdint.h>

#ifdef __cplusplus
extern "C" {
#endif

/**
 * Pure C11 POSIX crash-boundary & async-signal-safe breadcrumb recorder for the
 * isolated `:v8worker` OS extension host process (modeled after Chromium/Kiwi's
 * isolated extension process crash boundary).
 *
 * Captures fatal signals (SIGSEGV, SIGBUS, SIGILL, SIGFPE, SIGABRT), records the
 * active extension ID, worker generation, and execution stage to an atomic
 * breadcrumb file using only async-signal-safe syscalls, and chains cleanly to
 * the previous signal handler (so ART / tombstoned remain intact).
 */

int kiwi_signal_guard_install(const char* breadcrumb_file_path);

void kiwi_signal_guard_set_context(const char* extension_id,
                                   int32_t generation_id,
                                   const char* stage);

void kiwi_signal_guard_clear_context(void);

size_t kiwi_signal_guard_read_last_breadcrumb(char* out_buffer, size_t out_capacity);

int kiwi_signal_guard_clear_breadcrumb_file(void);

int kiwi_signal_guard_is_installed(void);

#ifdef __cplusplus
}
#endif

#endif /* KIWI_OS_SIGNAL_GUARD_H */
