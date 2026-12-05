/*
 * SLEEF C ABI shim for Lume.
 *
 * 设计要点：
 *   1. 动态加载 vendor 的 libsleef.so.4（不硬链接），缺库时标量回落，runtime 仍可用；
 *   2. AVX-512 / AVX2 内核函数带 target attribute，主 runtime 无需以 AVX-512 编译；
 *   3. 真 CPU 特性检测（__builtin_cpu_supports），无相应 ISA 时自动降级；
 *   4. 8 路 f64 批量 API，尾部与无 SIMD 场景逐标量处理。
 *
 * 上游：SLEEF 4.0.0（Boost Software License 1.0，见 licenses/SLEEF-BSL-1.0.txt）。
 */
#define _GNU_SOURCE
#include <dlfcn.h>
#include <immintrin.h>
#include <math.h>
#include <stdio.h>
#include <string.h>

typedef __m512d (*lume_d8_fn)(__m512d);
typedef __m256d (*lume_d4_fn)(__m256d);

static void *g_sleef_lib = NULL;
/* -1 = 未探测, 2 = AVX-512, 1 = AVX2, 0 = 不可用 */
static int g_backend = -1;
static lume_d8_fn g_sin8, g_cos8, g_exp8, g_log8, g_sqrt8;
static lume_d4_fn g_sin4, g_cos4, g_exp4, g_log4, g_sqrt4;

int lume_sleef_ready(void);
const char *lume_sleef_backend(void);
int lume_sleef_selftest(void);

/* 从本 shim 所在的 .so 目录解析同目录依赖，避免强依赖 LD_LIBRARY_PATH。 */
static int self_dir_path(const char *name, char *out, size_t cap) {
    Dl_info info;
    if (dladdr((void *)&lume_sleef_ready, &info) == 0 || info.dli_fname == NULL) return 0;
    const char *slash = strrchr(info.dli_fname, '/');
    if (slash == NULL) return 0;
    size_t dirlen = (size_t)(slash - info.dli_fname);
    size_t namelen = strlen(name);
    if (dirlen + 1 + namelen + 1 > cap) return 0;
    memcpy(out, info.dli_fname, dirlen);
    out[dirlen] = '/';
    memcpy(out + dirlen + 1, name, namelen + 1);
    return 1;
}

static void preload_deps(void) {
    char path[4096];
    /* libsleef.so.4 的 DT_NEEDED 含 libtlfloat.so.1；先以 RTLD_GLOBAL 装入，
       后续 dlopen libsleef 才能解析到它（即使未设 LD_LIBRARY_PATH）。 */
    if (self_dir_path("libtlfloat.so.1", path, sizeof(path))) {
        dlopen(path, RTLD_LAZY | RTLD_GLOBAL);
    }
    dlopen("libtlfloat.so.1", RTLD_LAZY | RTLD_GLOBAL);
}

static void probe(void) {
    if (g_backend >= 0) return;
    g_backend = 0;
    __builtin_cpu_init();
    const int has512 = __builtin_cpu_supports("avx512f");
    const int has2 = __builtin_cpu_supports("avx2");
    if (!has512 && !has2) return;

    preload_deps();

    char selfpath[4096];
    const char *env = getenv("LUME_SLEEF_LIB");
    if (env != NULL && env[0] != '\0') {
        g_sleef_lib = dlopen(env, RTLD_LAZY | RTLD_LOCAL);
    }
    if (g_sleef_lib == NULL && self_dir_path("libsleef.so.4", selfpath, sizeof(selfpath))) {
        g_sleef_lib = dlopen(selfpath, RTLD_LAZY | RTLD_LOCAL);
    }
    if (g_sleef_lib == NULL) {
        g_sleef_lib = dlopen("libsleef.so.4", RTLD_LAZY | RTLD_LOCAL);
    }
    if (g_sleef_lib == NULL) return;

    if (has512) {
        g_sin8 = (lume_d8_fn)dlsym(g_sleef_lib, "Sleef_sind8_u10avx512f");
        g_cos8 = (lume_d8_fn)dlsym(g_sleef_lib, "Sleef_cosd8_u10avx512f");
        g_exp8 = (lume_d8_fn)dlsym(g_sleef_lib, "Sleef_expd8_u10avx512f");
        g_log8 = (lume_d8_fn)dlsym(g_sleef_lib, "Sleef_logd8_u10avx512f");
        g_sqrt8 = (lume_d8_fn)dlsym(g_sleef_lib, "Sleef_sqrtd8_u05avx512f");
        if (g_sin8 && g_cos8 && g_exp8 && g_log8 && g_sqrt8) {
            g_backend = 2;
            return;
        }
    }
    if (has2) {
        g_sin4 = (lume_d4_fn)dlsym(g_sleef_lib, "Sleef_sind4_u10avx2");
        g_cos4 = (lume_d4_fn)dlsym(g_sleef_lib, "Sleef_cosd4_u10avx2");
        g_exp4 = (lume_d4_fn)dlsym(g_sleef_lib, "Sleef_expd4_u10avx2");
        g_log4 = (lume_d4_fn)dlsym(g_sleef_lib, "Sleef_logd4_u10avx2");
        g_sqrt4 = (lume_d4_fn)dlsym(g_sleef_lib, "Sleef_sqrtd4_u05avx2");
        if (g_sin4 && g_cos4 && g_exp4 && g_log4 && g_sqrt4) {
            g_backend = 1;
        }
    }
}

#define DEFINE_BATCH_FUNCS(OP, FN8, FN4, SCALAR)                              \
    __attribute__((target("avx512f")))                                        \
    static void OP##_avx512(const double *src, double *dst, int n) {           \
        lume_d8_fn f = FN8;                                                    \
        int i = 0;                                                             \
        for (; i + 8 <= n; i += 8) {                                           \
            _mm512_storeu_pd(dst + i, f(_mm512_loadu_pd(src + i)));            \
        }                                                                      \
        for (; i < n; i++) dst[i] = SCALAR(src[i]);                            \
    }                                                                          \
    __attribute__((target("avx2")))                                            \
    static void OP##_avx2(const double *src, double *dst, int n) {             \
        lume_d4_fn f = FN4;                                                    \
        int i = 0;                                                             \
        for (; i + 4 <= n; i += 4) {                                           \
            _mm256_storeu_pd(dst + i, f(_mm256_loadu_pd(src + i)));            \
        }                                                                      \
        for (; i < n; i++) dst[i] = SCALAR(src[i]);                            \
    }                                                                          \
    void lume_sleef_##OP##_batch8(const double *src, double *dst, int n) {     \
        probe();                                                               \
        if (g_backend == 2) OP##_avx512(src, dst, n);                          \
        else if (g_backend == 1) OP##_avx2(src, dst, n);                       \
        else for (int i = 0; i < n; i++) dst[i] = SCALAR(src[i]);              \
    }

DEFINE_BATCH_FUNCS(sin, g_sin8, g_sin4, sin)
DEFINE_BATCH_FUNCS(cos, g_cos8, g_cos4, cos)
DEFINE_BATCH_FUNCS(exp, g_exp8, g_exp4, exp)
DEFINE_BATCH_FUNCS(log, g_log8, g_log4, log)
DEFINE_BATCH_FUNCS(sqrt, g_sqrt8, g_sqrt4, sqrt)

const char *lume_sleef_backend(void) {
    probe();
    switch (g_backend) {
        case 2: return "sleef-avx512";
        case 1: return "sleef-avx2";
        default: return "none";
    }
}

int lume_sleef_ready(void) {
    probe();
    return g_backend > 0;
}

/* 0 = 全部通过, 1 = 数值不符, 2 = 未加载库, 3 = CPU 不支持 SIMD */
int lume_sleef_selftest(void) {
    probe();
    if (g_backend == 0) {
        if (!__builtin_cpu_supports("avx2") && !__builtin_cpu_supports("avx512f")) return 3;
        return 2;
    }
    double in[8], out[8];
    for (int i = 0; i < 8; i++) in[i] = 0.1 + (double)i * 0.05;

    lume_sleef_sin_batch8(in, out, 8);
    for (int i = 0; i < 8; i++) if (fabs(out[i] - sin(in[i])) > 1e-12) return 1;
    lume_sleef_cos_batch8(in, out, 8);
    for (int i = 0; i < 8; i++) if (fabs(out[i] - cos(in[i])) > 1e-12) return 1;
    lume_sleef_exp_batch8(in, out, 8);
    for (int i = 0; i < 8; i++) if (fabs(out[i] - exp(in[i])) > 1e-12) return 1;
    lume_sleef_log_batch8(in, out, 8);
    for (int i = 0; i < 8; i++) if (fabs(out[i] - log(in[i])) > 1e-12) return 1;
    lume_sleef_sqrt_batch8(in, out, 8);
    for (int i = 0; i < 8; i++) if (fabs(out[i] - sqrt(in[i])) > 1e-12) return 1;
    return 0;
}
