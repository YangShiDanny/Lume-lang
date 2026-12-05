#ifndef LUME_RT_NATIVE_H
#define LUME_RT_NATIVE_H

/*
 * Kotlin/Native cinterop 专用的扁平 ABI 声明。
 * 枚举在 C 里就是 int32_t，这里显式写成整数，避免 cinterop 生成枚举包装；
 * 函数签名与 ffi/headers/lume_abi.h 保持逐个一致，LUME_RT_ABI_VERSION 会在启动时校验。
 */

#include <stddef.h>
#include <stdint.h>

#define LUME_RT_ABI_VERSION 1

typedef struct {
    int32_t kind;
    uint64_t bits;
} lume_value;

typedef void (*lume_log_callback)(
    int32_t level, const char *target, size_t target_len,
    const char *message, size_t message_len, void *user_data);

typedef int64_t (*lume_kernel_fn)(int64_t, int64_t, int64_t, int64_t);

uint32_t lume_rt_abi_version(void);
int32_t lume_rt_init(void);
void lume_rt_shutdown(void);
const char *lume_rt_error(void);

void *lume_ffi_open(const char *path);
void *lume_ffi_sym(void *lib, const char *name);
void *lume_ffi_bind(void *lib, const char *name, int32_t ret,
                    size_t argc, const int32_t *argv);
int32_t lume_ffi_call(void *handle, const lume_value *args, lume_value *ret);
void lume_ffi_close(void *lib);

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
void lume_math_sin_batch(const double *src, double *dst, size_t n);
void lume_math_exp_batch(const double *src, double *dst, size_t n);

/* SLEEF 批量数学（可选扩展面）：8×f64 一次算，缺库时标量回落。 */
const char *lume_math_backend(void);
int lume_math_sleef_ready(void);
int lume_math_sleef_selftest(void);
void lume_math_sin_batch8(const double *src, double *dst, size_t n);
void lume_math_cos_batch8(const double *src, double *dst, size_t n);
void lume_math_exp_batch8(const double *src, double *dst, size_t n);
void lume_math_log_batch8(const double *src, double *dst, size_t n);
void lume_math_sqrt_batch8(const double *src, double *dst, size_t n);

/* 数组热路径（Zig SIMD）：4 路 i64 点积，a/b 各至少 n 个元素。 */
int64_t lume_array_dot_i64(const int64_t *a, const int64_t *b, size_t n);
int32_t lume_array_dot_selftest(void);

void lume_log_set_callback(lume_log_callback cb, void *user_data);

/* 结构化日志（扩展面）：fields 为 TLV 字节序列，见 docs/runtime-abi.md。 */
typedef void (*lume_log_callback_ex)(
    int32_t level, const char *target, size_t target_len,
    const char *message, size_t message_len,
    const uint8_t *fields, size_t fields_len, void *user_data);
void lume_log_set_callback_ex(lume_log_callback_ex cb, void *user_data);
void lume_log(int32_t level, const char *target, size_t target_len,
              const char *message, size_t message_len);
void lume_log_structured(int32_t level, const char *target, size_t target_len,
                         const char *message, size_t message_len,
                         const uint8_t *fields, size_t fields_len);
uint64_t lume_log_dropped_count(void);
uint64_t lume_log_filtered_count(void);
void lume_log_set_level(int32_t level);
void lume_log_set_sampling(uint32_t interval);

int64_t lume_str_find(const char *hay, size_t hay_len, const char *needle, size_t needle_len);
int64_t lume_str_rfind(const char *hay, size_t hay_len, const char *needle, size_t needle_len);
int64_t lume_str_find_byte(const char *hay, size_t hay_len, unsigned char byte);
int64_t lume_str_count(const char *hay, size_t hay_len, const char *needle, size_t needle_len);
int32_t lume_str_equal(const char *a, size_t a_len, const char *b, size_t b_len);
int32_t lume_str_iequal(const char *a, size_t a_len, const char *b, size_t b_len);
int32_t lume_str_compare(const char *a, size_t a_len, const char *b, size_t b_len);
uint64_t lume_str_hash(const char *text, size_t length, uint64_t seed);
uint64_t lume_str_bytesum(const char *text, size_t length);
int64_t lume_str_utf8_count(const char *text, size_t length);
int64_t lume_str_grapheme_count(const char *text, size_t length);
int64_t lume_str_word_count(const char *text, size_t length);
int64_t lume_str_sentence_count(const char *text, size_t length);
void lume_str_lower_ascii(char *buf, size_t length);
void lume_str_upper_ascii(char *buf, size_t length);
size_t lume_str_len(const char *text);
uint64_t lume_str_caps(void);
const char *lume_str_version(void);

int32_t lume_gpu_backend_count(void);
int32_t lume_gpu_backend_kind(int32_t index);
const char *lume_gpu_backend_name(int32_t index);
int32_t lume_gpu_active_backend(void);
int32_t lume_gpu_register_kernel(const char *name, lume_kernel_fn fn);
int64_t lume_gpu_launch_i64(const char *name, int64_t grid,
                            int64_t a0, int64_t a1, int64_t a2, int64_t a3);

/* GPU 阶段 1：PTX 设备 dispatch 骨架（新 runtime 才有；旧版 .so 不含这些符号）。 */
int32_t lume_gpu_register_kernel_ptx(const char *name, const char *ptx);
int32_t lume_gpu_ptx_kernel_count(void);
int32_t lume_gpu_api_ready(int32_t index);
int32_t lume_gpu_selftest(void);

void lume_runtime_init(void);

#endif
