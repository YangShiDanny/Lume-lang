/*
 * Lume 的 StringZilla C shim。
 *
 * 这里不链接 StringZilla 的静态库，而是直接包含需要的 C 99 头文件，调用其中的
 * serial/SWAR 内核（STRINGZILLA_HEADER_ONLY=1）。这样做的原因：
 *   1. vendor 源码完整保留，离线可复现；
 *   2. 只编译 Lume 实际用到的 find/compare/hash/utf8 几个族，构建快；
 *   3. Zig 运行时只需要一组稳定的 lume_sz_* C ABI，不被 StringZilla 的
 *      每架构内核符号表和链接器 LTO 行为绑架。
 *
 * 当前启用 serial/SWAR 后端；SIMD capability 的 vendor 源码仍在仓库中，
 * 后续可在 CMake 版静态库链接稳定后切换到 dispatch 版。
 */

#define STRINGZILLA_HEADER_ONLY 1
#define STRINGZILLA_WITH_LIBC 1
#define STRINGZILLA_TARGET_SERIAL 1
#define STRINGZILLA_TARGET_WESTMERE 0
#define STRINGZILLA_TARGET_GOLDMONT 0
#define STRINGZILLA_TARGET_HASWELL 0
#define STRINGZILLA_TARGET_SKYLAKE 0
#define STRINGZILLA_TARGET_ICELAKE 0

#include "stringzilla/types.h"
#include "stringzilla/capabilities.h"
#include "stringzilla/compare.h"
#include "stringzilla/find.h"
#include "stringzilla/hash.h"
#include "stringzilla/utf8_runes.h"
/* Unicode 大小写无关比较：serial scaffolding 只引入 utf8_runes/fold 子集，编译产物 ~48KB。 */
#include "stringzilla/utf8_uncased/serial.h"
/* UAX #29 分段计数：字素簇 / 词边界 / 句子边界的 serial 内核（含 tables，编译约 1s）。 */
#include "stringzilla/utf8_graphemes/serial.h"
#include "stringzilla/utf8_wordbreaks/serial.h"
#include "stringzilla/utf8_sentences/serial.h"

#if defined(__GNUC__) || defined(__clang__)
#define LUME_SZ_EXPORT __attribute__((visibility("default")))
#else
#define LUME_SZ_EXPORT
#endif

LUME_SZ_EXPORT int lume_sz_version_major(void) { return STRINGZILLA_VERSION_MAJOR; }
LUME_SZ_EXPORT int lume_sz_version_minor(void) { return STRINGZILLA_VERSION_MINOR; }
LUME_SZ_EXPORT int lume_sz_version_patch(void) { return STRINGZILLA_VERSION_PATCH; }

LUME_SZ_EXPORT sz_status_t lume_sz_capabilities_enabled_cpu(sz_capability_t *capabilities) {
    return sz_capabilities_enabled_cpu(capabilities);
}

LUME_SZ_EXPORT sz_status_t lume_sz_find_best(
    sz_cptr_t haystack, sz_size_t haystack_length, sz_cptr_t needle, sz_size_t needle_length,
    sz_cptr_t *match, sz_capability_t capabilities, sz_stream_t stream) {
    (void)capabilities;
    return sz_find_serial(haystack, haystack_length, needle, needle_length, match, stream);
}

LUME_SZ_EXPORT sz_status_t lume_sz_rfind_best(
    sz_cptr_t haystack, sz_size_t haystack_length, sz_cptr_t needle, sz_size_t needle_length,
    sz_cptr_t *match, sz_capability_t capabilities, sz_stream_t stream) {
    (void)capabilities;
    return sz_rfind_serial(haystack, haystack_length, needle, needle_length, match, stream);
}

LUME_SZ_EXPORT sz_status_t lume_sz_find_byte_best(
    sz_cptr_t haystack, sz_size_t haystack_length, sz_cptr_t needle,
    sz_cptr_t *match, sz_capability_t capabilities, sz_stream_t stream) {
    (void)capabilities;
    return sz_find_byte_serial(haystack, haystack_length, needle, match, stream);
}

LUME_SZ_EXPORT sz_status_t lume_sz_equal_best(
    sz_cptr_t a, sz_cptr_t b, sz_size_t length, sz_bool_t *equal,
    sz_capability_t capabilities, sz_stream_t stream) {
    (void)capabilities;
    return sz_equal_serial(a, b, length, equal, stream);
}

LUME_SZ_EXPORT sz_status_t lume_sz_order_best(
    sz_cptr_t a, sz_size_t a_length, sz_cptr_t b, sz_size_t b_length,
    sz_ordering_t *ordering, sz_capability_t capabilities, sz_stream_t stream) {
    (void)capabilities;
    return sz_order_serial(a, a_length, b, b_length, ordering, stream);
}

LUME_SZ_EXPORT sz_status_t lume_sz_hash_best(
    sz_cptr_t text, sz_size_t length, sz_u64_t seed, sz_u64_t *hash,
    sz_capability_t capabilities, sz_stream_t stream) {
    (void)capabilities;
    return sz_hash_serial(text, length, seed, hash, stream);
}

LUME_SZ_EXPORT sz_status_t lume_sz_bytesum_best(
    sz_cptr_t text, sz_size_t length, sz_u64_t *checksum,
    sz_capability_t capabilities, sz_stream_t stream) {
    (void)capabilities;
    return sz_bytesum_serial(text, length, checksum, stream);
}

LUME_SZ_EXPORT sz_status_t lume_sz_utf8_count_best(
    sz_cptr_t text, sz_size_t length, sz_size_t *count,
    sz_capability_t capabilities, sz_stream_t stream) {
    (void)capabilities;
    return sz_utf8_count_serial(text, length, count, stream);
}

/**
 * Unicode 大小写无关比较（zerolog 之外的第二个 UTF-8 能力）。
 * 用 StringZilla 的 uncased order：按 Unicode fold 语义逐码点比较。
 * 注意不改变字符串长度——像 ß <-> SS 这种一对多折叠不在 uncased order 覆盖范围。
 */
LUME_SZ_EXPORT sz_status_t lume_sz_utf8_iequal_best(
    sz_cptr_t a, sz_size_t a_length, sz_cptr_t b, sz_size_t b_length,
    sz_bool_t *equal, sz_capability_t capabilities, sz_stream_t stream) {
    (void)capabilities;
    sz_ordering_t ordering = sz_greater_k;
    sz_status_t status = sz_utf8_uncased_order_serial(a, a_length, b, b_length, &ordering, stream);
    *equal = (status == sz_success_k && ordering == sz_equal_k) ? sz_true_k : sz_false_k;
    return status;
}

/* UAX #29 分段计数。serial 内核需要 lengths 输出数组（每段一个 sz_size_t），
 * 段数上界是字节长度，所以按 length 分配即可；只把 count 交给 Lume，数组立即释放。 */
LUME_SZ_EXPORT sz_status_t lume_sz_utf8_graphemes_count_best(
    sz_cptr_t text, sz_size_t length, sz_size_t *count,
    sz_capability_t capabilities, sz_stream_t stream) {
    (void)capabilities;
    *count = 0;
    if (length == 0) return sz_success_k;
    sz_size_t *lengths = (sz_size_t *)malloc(length * sizeof(sz_size_t));
    if (!lengths) return sz_bad_alloc_k;
    sz_status_t status = sz_utf8_graphemes_serial(text, length, lengths, length, count, stream);
    free(lengths);
    return status;
}

LUME_SZ_EXPORT sz_status_t lume_sz_utf8_wordbreaks_count_best(
    sz_cptr_t text, sz_size_t length, sz_size_t *count,
    sz_capability_t capabilities, sz_stream_t stream) {
    (void)capabilities;
    *count = 0;
    if (length == 0) return sz_success_k;
    sz_size_t *lengths = (sz_size_t *)malloc(length * sizeof(sz_size_t));
    if (!lengths) return sz_bad_alloc_k;
    sz_status_t status = sz_utf8_wordbreaks_serial(text, length, lengths, length, count, stream);
    free(lengths);
    return status;
}

LUME_SZ_EXPORT sz_status_t lume_sz_utf8_sentences_count_best(
    sz_cptr_t text, sz_size_t length, sz_size_t *count,
    sz_capability_t capabilities, sz_stream_t stream) {
    (void)capabilities;
    *count = 0;
    if (length == 0) return sz_success_k;
    sz_size_t *lengths = (sz_size_t *)malloc(length * sizeof(sz_size_t));
    if (!lengths) return sz_bad_alloc_k;
    sz_status_t status = sz_utf8_sentences_serial(text, length, lengths, length, count, stream);
    free(lengths);
    return status;
}
