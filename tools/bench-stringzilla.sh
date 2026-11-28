#!/usr/bin/env bash
# StringZilla vs libc 吞吐基准。
# 直接对比 lume_sz_find_best（StringZilla serial/SWAR shim）与 glibc memmem、
# strlen 与 lume_sz_utf8_count_best 的原始吞吐，排除 FFI 层干扰。
# 结果受 CPU 频率/编译器优化影响，重点看同机相对比值，不要跨机比较绝对值。
set -euo pipefail

ROOT="$(cd "$(dirname "${BASH_SOURCE[0]}")/.." && pwd)"
BASE="${LUME_BENCH_DIR:-$HOME/WorkBuddy/tmp/LumeLang}"
OUT="$BASE/bench"
mkdir -p "$OUT"

CC="${CC:-cc}"
SHIM_SRC="$ROOT/core/native/lume_stringzilla_shim.c"
VENDOR="$ROOT/core/native/vendor/stringzilla/c"

cat > "$OUT/bench.c" <<'EOF'
#define _GNU_SOURCE
#include <stdio.h>
#include <stdlib.h>
#include <string.h>
#include <time.h>
#include <stdint.h>

typedef unsigned long sz_size_t;
typedef struct { sz_size_t begin; } sz_range_t;
typedef int sz_status_t;

extern sz_status_t lume_sz_find_best(const void *, sz_size_t, const void *, sz_size_t,
                                     const void **, uint64_t, void *);
extern sz_status_t lume_sz_utf8_count_best(const void *, sz_size_t, sz_size_t *,
                                           uint64_t, void *);

static double now(void) {
    struct timespec t; clock_gettime(CLOCK_MONOTONIC, &t);
    return t.tv_sec + t.tv_nsec / 1e9;
}

#define N 64
#define HAYSTACK_LEN (1u << 20)
#define NEEDLE_LEN 8
#define REPEAT 2000

int main(void) {
    static char hay[HAYSTACK_LEN];
    srand(42);
    for (size_t i = 0; i < HAYSTACK_LEN; i++) hay[i] = "abcdefghij"[rand() % 10];
    char needle[NEEDLE_LEN + 1];
    memcpy(needle, "abcdefgh", NEEDLE_LEN); needle[NEEDLE_LEN] = 0;
    // 确保有匹配
    memcpy(hay + HAYSTACK_LEN / 2, needle, NEEDLE_LEN);

    volatile size_t sink = 0;
    double t0, dt;

    t0 = now();
    for (int r = 0; r < REPEAT; r++) {
        const void *m = NULL;
        lume_sz_find_best(hay, HAYSTACK_LEN, needle, NEEDLE_LEN, &m, 0, NULL);
        sink += (size_t)m;
    }
    dt = now() - t0;
    double sz_gb = (double)HAYSTACK_LEN * REPEAT / dt / 1e9;

    t0 = now();
    for (int r = 0; r < REPEAT; r++) {
        char *m = memmem(hay, HAYSTACK_LEN, needle, NEEDLE_LEN);
        sink += (size_t)m;
    }
    dt = now() - t0;
    double libc_gb = (double)HAYSTACK_LEN * REPEAT / dt / 1e9;

    // UTF-8 计数：ASCII 串
    sz_size_t cnt = 0;
    t0 = now();
    for (int r = 0; r < REPEAT; r++)
        lume_sz_utf8_count_best(hay, HAYSTACK_LEN, &cnt, 0, NULL);
    dt = now() - t0;
    double sz_utf_gb = (double)HAYSTACK_LEN * REPEAT / dt / 1e9;

    t0 = now();
    for (int r = 0; r < REPEAT; r++) {
        sz_size_t n = 0;
        for (size_t i = 0; i < HAYSTACK_LEN; i++) n += (hay[i] & 0xC0) != 0x80;
        cnt += n;
    }
    dt = now() - t0;
    double naive_utf_gb = (double)HAYSTACK_LEN * REPEAT / dt / 1e9;

    printf("StringZilla find : %.3f GB/s\n", sz_gb);
    printf("libc memmem      : %.3f GB/s\n", libc_gb);
    printf("ratio (sz/libc)  : %.2fx\n", sz_gb / libc_gb);
    printf("StringZilla utf8 : %.3f GB/s\n", sz_utf_gb);
    printf("naive utf8 count : %.3f GB/s\n", naive_utf_gb);
    printf("ratio (sz/naive) : %.2fx\n", sz_utf_gb / naive_utf_gb);
    printf("(sink=%zu cnt=%zu)\n", (size_t)sink, (size_t)cnt);
    return 0;
}
EOF

echo "==> 编译基准程序"
"$CC" -O3 -std=c11 \
    -I"$VENDOR" \
    -I"$ROOT/core/native/vendor/stringzilla/include" \
    -I"$ROOT/core/native" \
    "$OUT/bench.c" "$SHIM_SRC" -o "$OUT/bench"

echo "==> 运行基准（haystack=1MiB, needle=8B, repeat=2000）"
"$OUT/bench"
