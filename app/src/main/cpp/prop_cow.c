#define _POSIX_C_SOURCE 200809L

#include <android/log.h>
#include <errno.h>
#include <fcntl.h>
#include <jni.h>
#include <limits.h>
#include <linux/futex.h>
#include <pthread.h>
#include <stdbool.h>
#include <stdint.h>
#include <stdlib.h>
#include <string.h>
#include <strings.h>
#include <sys/mman.h>
#include <sys/syscall.h>
#include <sys/system_properties.h>
#include <unistd.h>

#define LOG_TAG "ImPadCow"
#define IMPAD_PROP_VALUE_MAX 92u
#define IMPAD_PROP_INFO_NAME_OFFSET 96u
#define IMPAD_PROP_LONG_FLAG (1u << 16)

#define FLAG_CHAR_OK (1 << 0)
#define FLAG_FOLD_OK (1 << 1)
#define FLAG_ZUI_OK (1 << 2)
#define FLAG_VIVO_OK (1 << 3)
#define FLAG_FOLD_FAILED (1 << 4)

static pthread_mutex_t g_cow_lock = PTHREAD_MUTEX_INITIALIZER;

typedef enum {
    COW_UPDATED = 0,
    COW_ALREADY_SATISFIED = 1,
    COW_NOT_FOUND = 2,
    COW_FAILED = 3
} cow_result_t;

typedef struct {
    uintptr_t start;
    uintptr_t end;
    uint64_t offset;
    bool is_shared;
    char path[PATH_MAX];
} prop_vma_t;

typedef bool (*already_ok_fn)(const char *current_val);

static bool is_already_tablet_substr(const char *val) {
    return strstr(val, "tablet") != NULL;
}

static bool is_already_not_fold_display(const char *val) {
    return strcmp(val, "2") != 0;
}

static bool is_already_zui_pad(const char *val) {
    return strcasecmp(val, "PAD") == 0 || strcasecmp(val, "PAD_WITH_SIM") == 0;
}

static bool is_already_tablet_ci(const char *val) {
    return strcasecmp(val, "tablet") == 0;
}

static char *read_self_maps(size_t *out_len) {
    int fd = open("/proc/self/maps", O_RDONLY | O_CLOEXEC);
    if (fd < 0) {
        __android_log_print(ANDROID_LOG_ERROR, LOG_TAG, "open /proc/self/maps failed: %d", errno);
        return NULL;
    }

    size_t cap = 65536;
    size_t len = 0;
    char *buf = (char *)malloc(cap);
    if (buf == NULL) {
        close(fd);
        return NULL;
    }

    for (;;) {
        if (cap - len < 4096) {
            if (cap > (size_t)8 * 1024 * 1024) {
                free(buf);
                close(fd);
                return NULL;
            }
            size_t new_cap = cap * 2;
            char *next = (char *)realloc(buf, new_cap);
            if (next == NULL) {
                free(buf);
                close(fd);
                return NULL;
            }
            buf = next;
            cap = new_cap;
        }

        ssize_t n = read(fd, buf + len, cap - len - 1);
        if (n == 0) {
            break;
        }
        if (n < 0) {
            if (errno == EINTR) {
                continue;
            }
            __android_log_print(ANDROID_LOG_ERROR, LOG_TAG, "read /proc/self/maps failed: %d", errno);
            free(buf);
            close(fd);
            return NULL;
        }
        len += (size_t)n;
    }

    close(fd);
    buf[len] = '\0';
    *out_len = len;
    return buf;
}

static bool parse_prop_maps_line(const char *line, size_t line_len, prop_vma_t *out) {
    char *copy = (char *)malloc(line_len + 1);
    if (copy == NULL) {
        return false;
    }
    memcpy(copy, line, line_len);
    copy[line_len] = '\0';

    char *cursor = copy;
    char *range = strsep(&cursor, " ");
    char *perms = strsep(&cursor, " ");
    char *offset_s = strsep(&cursor, " ");
    char *dev = strsep(&cursor, " ");
    char *inode = strsep(&cursor, " ");
    char *path = cursor;

    bool ok = false;
    if (range != NULL && perms != NULL && offset_s != NULL && dev != NULL && inode != NULL && path != NULL) {
        while (*path == ' ' || *path == '\t') {
            path++;
        }
        size_t plen = strlen(path);
        while (plen > 0 && (path[plen - 1] == ' ' || path[plen - 1] == '\t' || path[plen - 1] == '\r')) {
            path[--plen] = '\0';
        }

        if (strlen(perms) == 4 &&
            perms[0] == 'r' &&
            (perms[3] == 's' || perms[3] == 'p') &&
            strncmp(path, "/dev/__properties__/", 20) == 0 &&
            strstr(path, " (deleted)") == NULL &&
            plen < sizeof(out->path)) {
            char *dash = strchr(range, '-');
            if (dash != NULL) {
                *dash = '\0';
                char *endptr1 = NULL;
                char *endptr2 = NULL;
                char *endptr3 = NULL;
                unsigned long long start_u = strtoull(range, &endptr1, 16);
                unsigned long long end_u = strtoull(dash + 1, &endptr2, 16);
                unsigned long long offset_u = strtoull(offset_s, &endptr3, 16);

                if (range[0] != '\0' &&
                    *(dash + 1) != '\0' &&
                    offset_s[0] != '\0' &&
                    endptr1 != NULL && *endptr1 == '\0' &&
                    endptr2 != NULL && *endptr2 == '\0' &&
                    endptr3 != NULL && *endptr3 == '\0' &&
                    start_u < end_u &&
                    end_u <= (unsigned long long)UINTPTR_MAX) {
                    out->start = (uintptr_t)start_u;
                    out->end = (uintptr_t)end_u;
                    out->offset = (uint64_t)offset_u;
                    out->is_shared = (perms[3] == 's');
                    memcpy(out->path, path, plen + 1);
                    ok = true;
                }
            }
        }
    }

    free(copy);
    return ok;
}

static bool find_prop_vma(uintptr_t addr, prop_vma_t *out) {
    size_t maps_len = 0;
    char *maps = read_self_maps(&maps_len);
    if (maps == NULL) {
        return false;
    }

    bool found = false;
    const char *p = maps;
    const char *end = maps + maps_len;
    while (p < end) {
        const char *nl = (const char *)memchr(p, '\n', (size_t)(end - p));
        size_t line_len = (nl != NULL) ? (size_t)(nl - p) : (size_t)(end - p);
        prop_vma_t cand;
        if (parse_prop_maps_line(p, line_len, &cand) && cand.start <= addr && addr < cand.end) {
            *out = cand;
            found = true;
            break;
        }
        p = (nl != NULL) ? (nl + 1) : end;
    }

    free(maps);
    return found;
}

static cow_result_t override_property_cow(
    const char *name,
    const char *new_value,
    already_ok_fn already_ok
) {
    size_t new_len = strlen(new_value);
    if (new_len >= IMPAD_PROP_VALUE_MAX) {
        return COW_FAILED;
    }

    const prop_info *pi = __system_property_find(name);
    if (pi == NULL) {
        return COW_NOT_FOUND;
    }

    uintptr_t pi_addr = (uintptr_t)pi;
    prop_vma_t vma;
    if (!find_prop_vma(pi_addr, &vma)) {
        __android_log_print(ANDROID_LOG_ERROR, LOG_TAG, "no /dev/__properties__ VMA for %s", name);
        return COW_FAILED;
    }

    size_t name_with_nul = strlen(name) + 1;
    uintptr_t offset_in_vma = pi_addr - vma.start;
    uintptr_t vma_len = vma.end - vma.start;
    if (offset_in_vma > vma_len ||
        IMPAD_PROP_INFO_NAME_OFFSET + name_with_nul > (size_t)(vma_len - offset_in_vma)) {
        __android_log_print(ANDROID_LOG_ERROR, LOG_TAG, "prop_info out of VMA bounds for %s", name);
        return COW_FAILED;
    }

    const uint8_t *pi_bytes = (const uint8_t *)pi_addr;
    if (memcmp(pi_bytes + IMPAD_PROP_INFO_NAME_OFFSET, name, name_with_nul) != 0) {
        __android_log_print(ANDROID_LOG_ERROR, LOG_TAG, "prop_info name mismatch for %s", name);
        return COW_FAILED;
    }

    const uint32_t *serial_ro = (const uint32_t *)pi_addr;
    uint32_t s1 = __atomic_load_n(serial_ro, __ATOMIC_ACQUIRE);
    if ((s1 & 1u) != 0u || (s1 & IMPAD_PROP_LONG_FLAG) != 0u) {
        __android_log_print(ANDROID_LOG_WARN, LOG_TAG, "unsupported serial 0x%x for %s", s1, name);
        return COW_FAILED;
    }

    char cur_val[IMPAD_PROP_VALUE_MAX + 1];
    memcpy(cur_val, pi_bytes + 4, IMPAD_PROP_VALUE_MAX);
    cur_val[IMPAD_PROP_VALUE_MAX] = '\0';
    __atomic_thread_fence(__ATOMIC_ACQUIRE);
    uint32_t s2 = __atomic_load_n(serial_ro, __ATOMIC_ACQUIRE);
    if (s1 == s2 && already_ok(cur_val)) {
        return COW_ALREADY_SATISFIED;
    }

    if (vma.is_shared) {
        if ((sizeof(off_t) == 4 && vma.offset > (uint64_t)LONG_MAX) ||
            vma.offset > (uint64_t)LLONG_MAX) {
            return COW_FAILED;
        }
        int fd = open(vma.path, O_RDONLY | O_CLOEXEC);
        if (fd < 0) {
            __android_log_print(ANDROID_LOG_ERROR, LOG_TAG, "open %s failed: %d", vma.path, errno);
            return COW_FAILED;
        }
        void *mapped = mmap(
            (void *)vma.start,
            (size_t)vma_len,
            PROT_READ | PROT_WRITE,
            MAP_PRIVATE | MAP_FIXED,
            fd,
            (off_t)vma.offset
        );
        int saved_errno = errno;
        close(fd);
        if (mapped == MAP_FAILED || (uintptr_t)mapped != vma.start) {
            __android_log_print(ANDROID_LOG_ERROR, LOG_TAG, "MAP_PRIVATE mmap failed for %s: %d", vma.path, saved_errno);
            return COW_FAILED;
        }
    } else {
        if (mprotect((void *)vma.start, (size_t)vma_len, PROT_READ | PROT_WRITE) != 0) {
            __android_log_print(ANDROID_LOG_ERROR, LOG_TAG, "mprotect RW failed for %s: %d", vma.path, errno);
            return COW_FAILED;
        }
    }

    uint32_t *serial_mut = (uint32_t *)pi_addr;
    uint32_t old_serial = __atomic_load_n(serial_mut, __ATOMIC_ACQUIRE);
    if ((old_serial & 1u) != 0u || (old_serial & IMPAD_PROP_LONG_FLAG) != 0u) {
        (void)mprotect((void *)vma.start, (size_t)vma_len, PROT_READ);
        __android_log_print(ANDROID_LOG_WARN, LOG_TAG, "post-remap unsupported serial 0x%x for %s", old_serial, name);
        return COW_FAILED;
    }
    uint32_t next_counter = ((old_serial & 0xFFFFu) + 2u) & 0xFFFEu;
    uint32_t new_serial = ((uint32_t)new_len << 24) | next_counter;

    __atomic_store_n(serial_mut, old_serial | 1u, __ATOMIC_RELEASE);
    __atomic_thread_fence(__ATOMIC_SEQ_CST);

    uint8_t *val_mut = (uint8_t *)(pi_addr + 4);
    memcpy(val_mut, new_value, new_len);
    memset(val_mut + new_len, 0, IMPAD_PROP_VALUE_MAX - new_len);
    __atomic_store_n(serial_mut, new_serial, __ATOMIC_RELEASE);
    syscall(SYS_futex, serial_mut, FUTEX_WAKE, INT_MAX, NULL, NULL, 0);

    if (mprotect((void *)vma.start, (size_t)vma_len, PROT_READ) != 0) {
        __android_log_print(ANDROID_LOG_WARN, LOG_TAG, "mprotect RO failed for %s: %d", vma.path, errno);
    }

    return COW_UPDATED;
}

static bool is_cow_ok(cow_result_t res) {
    return res == COW_UPDATED || res == COW_ALREADY_SATISFIED;
}

__attribute__((visibility("default")))
JNIEXPORT jint JNICALL
Java_io_github_ezta23x_impadultra_core_PropCowNative_nativeApplyPadProperties(
    JNIEnv *env,
    jclass clazz
) {
    (void)env;
    (void)clazz;

    pthread_mutex_lock(&g_cow_lock);
    cow_result_t char_res = override_property_cow("ro.build.characteristics", "tablet", is_already_tablet_substr);
    cow_result_t fold_res = override_property_cow("persist.sys.muiltdisplay_type", "0", is_already_not_fold_display);
    cow_result_t zui_res = override_property_cow("ro.config.zui.devicetype", "PAD", is_already_zui_pad);
    cow_result_t vivo_res = override_property_cow("ro.vivo.device.type", "tablet", is_already_tablet_ci);
    pthread_mutex_unlock(&g_cow_lock);

    jint mask = 0;
    if (is_cow_ok(char_res)) mask |= FLAG_CHAR_OK;
    if (is_cow_ok(fold_res)) mask |= FLAG_FOLD_OK;
    if (is_cow_ok(zui_res)) mask |= FLAG_ZUI_OK;
    if (is_cow_ok(vivo_res)) mask |= FLAG_VIVO_OK;
    if (fold_res == COW_FAILED) mask |= FLAG_FOLD_FAILED;

    __android_log_print(
        ANDROID_LOG_INFO,
        LOG_TAG,
        "COW mask=0x%x (char=%d, fold=%d, zui=%d, vivo=%d)",
        (unsigned int)mask,
        (int)char_res,
        (int)fold_res,
        (int)zui_res,
        (int)vivo_res
    );

    return mask;
}
