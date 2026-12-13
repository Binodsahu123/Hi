#ifndef KIWI_CRX_STREAM_PARSER_H
#define KIWI_CRX_STREAM_PARSER_H

#include <stddef.h>
#include <stdint.h>

#ifdef __cplusplus
extern "C" {
#endif

/**
 * Pure C11 zero-allocation streaming CRX2 / CRX3 / plain-ZIP header inspector
 * modeled after Chromium/Kiwi's `crx_file::CrxFileHeader`.
 *
 * Inspects package headers via POSIX `open/pread` without copying multi-MB
 * `.crx` archives into JVM byte arrays or heap memory, preventing OOM during install.
 */
typedef enum {
    KIWI_PKG_INVALID = 0,
    KIWI_PKG_PLAIN_ZIP = 1,
    KIWI_PKG_CRX2 = 2,
    KIWI_PKG_CRX3 = 3
} kiwi_package_format_t;

typedef struct {
    kiwi_package_format_t format;
    uint32_t version;
    uint64_t zip_offset;
    uint64_t archive_size;
    uint32_t header_bytes;
    int valid;
} kiwi_crx_inspect_result_t;

int kiwi_crx_inspect_file(const char* file_path, kiwi_crx_inspect_result_t* out_result);

#ifdef __cplusplus
}
#endif

#endif /* KIWI_CRX_STREAM_PARSER_H */
