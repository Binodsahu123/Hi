#ifndef _POSIX_C_SOURCE
#define _POSIX_C_SOURCE 200809L
#endif

#include "kiwi_crx_stream_parser.h"

#include <errno.h>
#include <fcntl.h>
#include <string.h>
#include <sys/stat.h>
#include <unistd.h>

static uint32_t read_le32(const uint8_t* p) {
    return ((uint32_t)p[0]) |
           ((uint32_t)p[1] << 8) |
           ((uint32_t)p[2] << 16) |
           ((uint32_t)p[3] << 24);
}

static int pread_exact(int fd, void* buf, size_t len, off_t offset) {
    uint8_t* dst = (uint8_t*)buf;
    size_t done = 0;
    while (done < len) {
        ssize_t n = pread(fd, dst + done, len - done, offset + (off_t)done);
        if (n > 0) {
            done += (size_t)n;
        } else if (n < 0 && errno == EINTR) {
            continue;
        } else {
            return 0;
        }
    }
    return 1;
}

int kiwi_crx_inspect_file(const char* file_path, kiwi_crx_inspect_result_t* out_result) {
    if (!file_path || !out_result) return 0;
    memset(out_result, 0, sizeof(*out_result));

    int fd = open(file_path, O_RDONLY | O_CLOEXEC);
    if (fd < 0) return 0;

    struct stat st;
    if (fstat(fd, &st) != 0 || !S_ISREG(st.st_mode) || st.st_size < 16) {
        close(fd);
        return 0;
    }

    const uint64_t file_size = (uint64_t)st.st_size;
    out_result->archive_size = file_size;

    uint8_t head[16];
    if (!pread_exact(fd, head, sizeof(head), 0)) {
        close(fd);
        return 0;
    }

    /* Plain ZIP magic: PK\x03\x04 or PK\x05\x06 */
    if (head[0] == 'P' && head[1] == 'K' &&
        ((head[2] == 0x03 && head[3] == 0x04) || (head[2] == 0x05 && head[3] == 0x06))) {
        out_result->format = KIWI_PKG_PLAIN_ZIP;
        out_result->version = 0;
        out_result->zip_offset = 0;
        out_result->header_bytes = 0;
        out_result->valid = 1;
        close(fd);
        return 1;
    }

    /* CRX magic: Cr24 */
    if (head[0] == 'C' && head[1] == 'r' && head[2] == '2' && head[3] == '4') {
        const uint32_t version = read_le32(head + 4);
        out_result->version = version;

        if (version == 3) {
            const uint32_t hdr_size = read_le32(head + 8);
            const uint64_t zip_off = 12ULL + (uint64_t)hdr_size;
            if (zip_off + 4ULL <= file_size) {
                uint8_t zip_magic[4];
                if (pread_exact(fd, zip_magic, sizeof(zip_magic), (off_t)zip_off) &&
                    zip_magic[0] == 'P' && zip_magic[1] == 'K') {
                    out_result->format = KIWI_PKG_CRX3;
                    out_result->zip_offset = zip_off;
                    out_result->header_bytes = (uint32_t)zip_off;
                    out_result->valid = 1;
                    close(fd);
                    return 1;
                }
            }
        } else if (version == 2) {
            const uint32_t pubkey_len = read_le32(head + 8);
            const uint32_t sig_len = read_le32(head + 12);
            const uint64_t zip_off = 16ULL + (uint64_t)pubkey_len + (uint64_t)sig_len;
            if (zip_off + 4ULL <= file_size) {
                uint8_t zip_magic[4];
                if (pread_exact(fd, zip_magic, sizeof(zip_magic), (off_t)zip_off) &&
                    zip_magic[0] == 'P' && zip_magic[1] == 'K') {
                    out_result->format = KIWI_PKG_CRX2;
                    out_result->zip_offset = zip_off;
                    out_result->header_bytes = (uint32_t)zip_off;
                    out_result->valid = 1;
                    close(fd);
                    return 1;
                }
            }
        }
    }

    close(fd);
    return 0;
}
