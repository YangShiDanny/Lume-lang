#ifndef LUME_ABI_H
#define LUME_ABI_H

#include <stddef.h>
#include <stdint.h>

/* ABI 版本由 Kotlin/JVM 与 Kotlin/Native 在启动时校验；结构或语义变化必须递增。 */
#define LUME_RT_ABI_VERSION 1

#ifdef __cplusplus
extern "C" {
#endif

/* ============================================================
 * Lume 原生运行时 ABI（由 core/native/lume_rt.zig 实现）
 * 所有字符串为 UTF-8，长度显式给出，不依赖 NUL 结尾。
 * ============================================================ */

typedef enum {
    LUME_OK = 0,
    LUME_BAD_ARG = 1,
    LUME_NOT_FOUND = 2,
    LUME_UNSUPPORTED = 3,
    LUME_INTERNAL = 4,
} lume_status;

typedef enum {
    LUME_VOID = 0,
    LUME_I64 = 1,
    LUME_F64 = 2,
    LUME_PTR = 3,
} lume_value_kind;

typedef enum {
    LUME_LOG_TRACE = 0,
    LUME_LOG_DEBUG = 1,
    LUME_LOG_INFO = 2,
    LUME_LOG_WARN = 3,
    LUME_LOG_ERROR = 4,
} lume_log_level;

typedef enum {
    LUME_GPU_NONE = 0,
    LUME_GPU_CUDA = 1,
    LUME_GPU_ONEAPI = 2,
    LUME_GPU_VULKAN = 3,
} lume_gpu_backend;

typedef struct {
    lume_value_kind kind;
    uint64_t bits;
} lume_value;

typedef void (*lume_log_callback)(
    lume_log_level level,
    const char* target,
    size_t target_len,
    const char* message,
    size_t message_len,
    void* user_data
);

/* kernel 签名统一为 4 个 i64 标量参数，返回 i64；f32/f64 按位模式传入。 */
typedef int64_t (*lume_kernel_fn)(int64_t, int64_t, int64_t, int64_t);

/* 生命周期 */
uint32_t lume_rt_abi_version(void);
int lume_rt_init(void);
void lume_rt_shutdown(void);
const char* lume_rt_error(void);

/* FFI：bind 一次，call 多次；签名最多 8 参数 */
void* lume_ffi_open(const char* path);
void* lume_ffi_sym(void* lib, const char* name);
void* lume_ffi_bind(void* lib, const char* name, lume_value_kind ret,
                    size_t argc, const lume_value_kind* argv);
int lume_ffi_call(void* handle, const lume_value* args, lume_value* ret);
void lume_ffi_close(void* lib);

/* 数学：exact 走 libm，fast 走 LLVM 内建；batch 显式 4 路向量 */
double lume_math_sin_exact(double x);
double lume_math_cos_exact(double x);
double lume_math_tan_exact(double x);
double lume_math_exp_exact(double x);
double lume_math_log_exact(double x);
double lume_math_sqrt_exact(double x);
double lume_math_pow_exact(double x, double y);
double lume_math_sin_fast(double x);
double lume_math_cos_fast(double x);
double lume_math_exp_fast(double x);
double lume_math_log_fast(double x);
void lume_math_sin_batch(const double* src, double* dst, size_t n);
void lume_math_exp_batch(const double* src, double* dst, size_t n);

/* 数组热路径：4 路 i64 SIMD 点积（a/b 各至少 n 个元素），0 = selftest 通过 */
int64_t lume_array_dot_i64(const int64_t* a, const int64_t* b, size_t n);
int lume_array_dot_selftest(void);

/* 日志：热路径只编码，不格式化；回调发生在后台线程 */
void lume_log_set_callback(lume_log_callback cb, void* user_data);
void lume_log(lume_log_level level, const char* target, size_t target_len,
              const char* message, size_t message_len);
/* SPSC 环满时热路径丢事件并计数；语义是"绝不阻塞生产者"。 */
uint64_t lume_log_dropped_count(void);

/* 结构化日志（扩展面）：fields 为 TLV 字节序列，格式见 docs/runtime-abi.md。 */
typedef void (*lume_log_callback_ex)(
    int32_t level, const char* target, size_t target_len,
    const char* message, size_t message_len,
    const uint8_t* fields, size_t fields_len, void* user_data);
void lume_log_set_callback_ex(lume_log_callback_ex cb, void* user_data);
void lume_log_structured(int32_t level, const char* target, size_t target_len,
                         const char* message, size_t message_len,
                         const uint8_t* fields, size_t fields_len);
/* 生产者侧级别/采样过滤与环满丢弃分开计数。 */
uint64_t lume_log_filtered_count(void);
void lume_log_set_level(int32_t level);
void lume_log_set_sampling(uint32_t interval);

/* 字符串：字符操作走 StringZilla，长度显式、不拷贝；未找到返回 -1（i64） */
int64_t lume_str_find(const char* hay, size_t hay_len, const char* needle, size_t needle_len);
int64_t lume_str_rfind(const char* hay, size_t hay_len, const char* needle, size_t needle_len);
int64_t lume_str_find_byte(const char* hay, size_t hay_len, unsigned char byte);
int64_t lume_str_count(const char* hay, size_t hay_len, const char* needle, size_t needle_len);
int lume_str_equal(const char* a, size_t a_len, const char* b, size_t b_len);
/* Unicode 大小写无关比较（StringZilla utf8_uncased order）；不改变长度，ß↔SS 这类一对多折叠不在覆盖范围。 */
int lume_str_iequal(const char* a, size_t a_len, const char* b, size_t b_len);
int lume_str_compare(const char* a, size_t a_len, const char* b, size_t b_len);
uint64_t lume_str_hash(const char* text, size_t length, uint64_t seed);
uint64_t lume_str_bytesum(const char* text, size_t length);
int64_t lume_str_utf8_count(const char* text, size_t length);
/* UAX #29 分段计数：字素簇（可见字符）/ 词边界段（含空白段）/ 句子边界段。 */
int64_t lume_str_grapheme_count(const char* text, size_t length);
int64_t lume_str_word_count(const char* text, size_t length);
int64_t lume_str_sentence_count(const char* text, size_t length);
void lume_str_lower_ascii(char* buf, size_t length);
void lume_str_upper_ascii(char* buf, size_t length);
size_t lume_str_len(const char* text);
uint64_t lume_str_caps(void);
const char* lume_str_version(void);

/* GPU：按 CUDA -> oneAPI -> Vulkan 优先级探测；无库时回落到 CPU kernel */
int lume_gpu_backend_count(void);
lume_gpu_backend lume_gpu_backend_kind(int index);
const char* lume_gpu_backend_name(int index);
lume_gpu_backend lume_gpu_active_backend(void);
int lume_gpu_register_kernel(const char* name, lume_kernel_fn fn);
int64_t lume_gpu_launch_i64(const char* name, int64_t grid,
                            int64_t a0, int64_t a1, int64_t a2, int64_t a3);

/* 兼容旧入口 */
void lume_runtime_init(void);

#ifdef __cplusplus
}
#endif

#endif
