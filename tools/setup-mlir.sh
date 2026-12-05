#!/usr/bin/env bash
# 本地准备 MLIR 工具链 + Kotlin Panama FFI 所需的 C ABI 共享库（无需 root，走镜像）。
set -euo pipefail

ROOT_DIR="$(cd "$(dirname "$0")/.." && pwd)"
BASE="$HOME/WorkBuddy/tmp/LumeLang"
OFFICIAL="$BASE/LLVM-23.1.5-Linux-X64"
mkdir -p "$BASE"

# 1. 官方 LLVM 包（提供 mlir-opt / mlir-translate，以及官方动态库）
if [ ! -x "$OFFICIAL/bin/mlir-opt" ]; then
    echo "==> 从 gh-proxy 下载官方 LLVM 23.1.5（约 1.9G）"
    curl -fL --retry 2 -o "$BASE/LLVM-23.1.5-Linux-X64.tar.xz" \
        'https://gh-proxy.com/https://github.com/llvm/llvm-project/releases/download/llvmorg-23.1.5/LLVM-23.1.5-Linux-X64.tar.xz'
    tar -xJf "$BASE/LLVM-23.1.5-Linux-X64.tar.xz" \
        "$OFFICIAL/bin/mlir-opt" "$OFFICIAL/bin/mlir-translate" \
        --wildcards "$OFFICIAL/lib/*.so*" 2>/dev/null || true
fi

# 2. apt 包（提供 libMLIR.so 与 libMLIRCAPI*.a；官方 release 包没有 C API 静态库）
VER='23.1.6~++20261116013850+5b10d2d74929-1~exp1~20261116133903.98'
MIRROR='https://mirrors.tuna.tsinghua.edu.cn/llvm-apt/noble/pool/main/l/llvm-toolchain-23'
LIBDIR="$BASE/mlir-root/usr/lib/llvm-23/lib"
mkdir -p "$BASE/mlir-root"
cd "$BASE"
for pkg in libllvm23 libmlir-23 libmlir-23-dev mlir-23-tools; do
    [ -s "$pkg.deb" ] || curl -fLs --retry 3 -o "$pkg.deb" "$MIRROR/${pkg}_${VER}_amd64.deb"
    [ -d "extract-$pkg" ] || mkdir -p "extract-$pkg"
    ( cd "extract-$pkg" && ar x "../$pkg.deb" && bsdtar -xf data.tar.zst -C ../mlir-root 2>/dev/null ) || true
done

# libllvm23 把 .so 放在 usr/lib/x86_64-linux-gnu，而 libMLIR.so 的 RUNPATH 指向 llvm-23/lib。
# 这里补一个符号链接，避免 Java dlopen 误取系统 LLVM（Arch 的 LLVM 不带 M68k target）。
mkdir -p "$LIBDIR"
for f in "$BASE"/mlir-root/usr/lib/*/libLLVM.so.*; do
    [ -e "$f" ] || continue
    ln -sf "$f" "$LIBDIR/$(basename "$f")"
done
[ -e "$LIBDIR/libLLVM.so" ] || {
    target=$(find "$LIBDIR" -maxdepth 1 -name 'libLLVM.so.*' | head -1)
    [ -n "$target" ] && ln -sf "$target" "$LIBDIR/libLLVM.so"
}

# apt 版 libLLVM 还依赖 Ubuntu 的 libedit/libz3/libxml2/libicu；Arch 系统中的同名库
# soname 不同，dlopen 会失败。从 USTC Ubuntu 镜像补齐并链接到同一个 RUNPATH。
ensure_ubuntu_dep() {
    name="$1"; url="$2"; pattern="$3"
    [ -s "$BASE/$name.deb" ] || curl -fLs --retry 3 -o "$BASE/$name.deb" "$url"
    mkdir -p "$BASE/extract-$name" "$BASE/mlir-deps"
    ( cd "$BASE/extract-$name" && ar x "../$name.deb" && bsdtar -xf data.tar.zst -C ../mlir-root 2>/dev/null ) || true
    for f in $(find "$BASE/mlir-root/usr/lib" -name "$pattern" 2>/dev/null); do
        # LIBDIR 本身也在 mlir-root/usr/lib 下，跳过已有链接，否则会 ln 出指向自己的环。
        case "$f" in "$LIBDIR"/*) continue;; esac
        # 兼容库以真实文件复制到 mlir-deps，由 tools/verify.sh 加进 LD_LIBRARY_PATH。
        # 早期版本在 LIBDIR 内建 symlink，一旦自环就再也无法 unlink（部分沙箱禁止替换）。
        cp -fL "$f" "$BASE/mlir-deps/$(basename "$f")" 2>/dev/null || true
        dest="$LIBDIR/$(basename "$f")"
        # 已存在就不再覆盖：自环符号链接在部分沙箱里无法 unlink/replace。
        if [ -e "$dest" ] || [ -L "$dest" ]; then continue; fi
        ln -sfn "$f" "$dest"
    done
}
ensure_ubuntu_dep libedit2 \
  'https://mirrors.ustc.edu.cn/ubuntu/pool/main/libe/libedit/libedit2_3.1-20230828-1build1_amd64.deb' \
  'libedit.so.2'
ensure_ubuntu_dep libz3-4 \
  'https://mirrors.ustc.edu.cn/ubuntu/pool/universe/z/z3/libz3-4_4.13.3-1build1_amd64.deb' \
  'libz3.so.4'
ensure_ubuntu_dep libxml2 \
  'https://mirrors.ustc.edu.cn/ubuntu/pool/main/libx/libxml2/libxml2_2.9.14+dfsg-1.3ubuntu3_amd64.deb' \
  'libxml2.so.2'
ensure_ubuntu_dep libicu74 \
  'https://mirrors.ustc.edu.cn/ubuntu/pool/main/i/icu/libicu74_74.2-1ubuntu3.1_amd64.deb' \
  'libicu*.so.74'

# 3. 把 C API 静态库链成单个 .so，供 Kotlin 通过 Panama FFI 直接调用。
#    这里只做链接，不编写任何 C/C++ 源码。
CAPI="$BASE/lume-native/liblume-mlir-capi.so"
if [ -f "$LIBDIR/libMLIRCAPIIR.a" ] && [ ! -s "$CAPI" ]; then
    echo "==> 生成 $CAPI"
    mkdir -p "$(dirname "$CAPI")"
    ( cd "$LIBDIR" && clang++ -shared -o "$CAPI" \
        -Wl,--whole-archive \
        libMLIRCAPIIR.a libMLIRCAPITransforms.a libMLIRCAPIConversion.a \
        libMLIRCAPIRegisterEverything.a libMLIRCAPIExecutionEngine.a \
        libMLIRCAPITarget.a libMLIRCAPIFunc.a libMLIRCAPIArith.a \
        libMLIRCAPIControlFlow.a libMLIRCAPISCF.a libMLIRCAPILLVM.a \
        libMLIRExecutionEngine.a libMLIRExecutionEngineUtils.a \
        -Wl,--no-whole-archive \
        -L"$LIBDIR" -lMLIR -lLLVM \
        -Wl,--disable-new-dtags -Wl,-rpath,"$LIBDIR" -Wl,--allow-shlib-undefined )
fi

# 4. Zig 原生运行时（FFI / 数学 / 日志 / GPU 探测）。走 Arch USTC 镜像，无需 root。
ZIG_ROOT="$BASE/zig-root"
ZIG="$ZIG_ROOT/usr/bin/zig"
ZIG_ARCH='https://mirrors.ustc.edu.cn/cachyos/repo/x86_64_v4/cachyos-extra-v4'
ZIG_EXTRA='https://mirrors.ustc.edu.cn/archlinux/extra/os/x86_64'
if [ ! -x "$ZIG" ] || [ ! -f "$ZIG_ROOT/usr/lib/zig/std/std.zig" ]; then
    echo "==> 从 Arch 镜像下载 Zig 0.17.1"
    mkdir -p "$ZIG_ROOT" "$BASE/zig-deps"
    [ -s "$BASE/zig-0.17.1.pkg.tar.zst" ] || \
        curl -fLs --retry 2 -o "$BASE/zig-0.17.1.pkg.tar.zst" "$ZIG_ARCH/zig-0.17.1-1.1-x86_64_v4.pkg.tar.zst"
    [ -s "$BASE/zig-extra.pkg.tar.zst" ] || \
        curl -fLs --retry 2 -o "$BASE/zig-extra.pkg.tar.zst" "$ZIG_EXTRA/zig-0.17.1-1-x86_64.pkg.tar.zst"
    # cachyos 版带 clang22 运行依赖但不带 std；extra 版带 std。两者叠加即可。
    for p in "$BASE/zig-0.17.1.pkg.tar.zst" "$BASE/zig-extra.pkg.tar.zst"; do
        tar --zstd -xf "$p" -C "$ZIG_ROOT" 2>/dev/null || true
    done
    for u in $(pacman -Sp zig 2>/dev/null | grep -v '/zig-'); do
        f=$(basename "$u")
        [ -s "$BASE/zig-deps/$f" ] || curl -fLs --retry 2 -o "$BASE/zig-deps/$f" "$u"
        tar --zstd -xf "$BASE/zig-deps/$f" -C "$ZIG_ROOT" 2>/dev/null || true
    done
fi

# 5. StringZilla：vendor 的 C 99 头文件 + serial/SWAR 内核，经稳定 C shim 供 Zig 调用。
#    不用 StringZilla 的 CMake 静态库：那套 LTO/多架构归档在本机 10MB /tmp 下既慢又容易被链接器打爆。
SZ_SRC="$ROOT_DIR/core/native/vendor/stringzilla"
SZ_SHIM="$ROOT_DIR/core/native/lume_stringzilla_shim.c"
SZ_OBJ="$BASE/scratch/lume_stringzilla_shim.o"
mkdir -p "$BASE/scratch"
export TMPDIR="$BASE/scratch"
if [ ! -s "$SZ_OBJ" ] || [ "$SZ_SHIM" -nt "$SZ_OBJ" ] || \
   [ -n "$(find "$SZ_SRC/c/stringzilla" "$SZ_SRC/include/stringzilla" \( -name '*.h' -o -name '*.cuh' \) -newer "$SZ_OBJ" -print -quit 2>/dev/null)" ]; then
    echo "==> 编译 StringZilla shim $SZ_OBJ"
    cc -std=c11 -O2 -g0 -fPIC \
        -I"$SZ_SRC/c" -I"$SZ_SRC/include" \
        -c "$SZ_SHIM" -o "$SZ_OBJ"
fi

SLEEF_SHIM="$ROOT_DIR/core/native/lume_sleef_shim.c"
SLEEF_OBJ="$BASE/scratch/lume_sleef_shim.o"
SLEEF_SRC="$ROOT_DIR/core/native/vendor/sleef"
mkdir -p "$BASE/scratch"
if [ ! -s "$SLEEF_OBJ" ] || [ "$SLEEF_SHIM" -nt "$SLEEF_OBJ" ]; then
    echo "==> 编译 SLEEF shim $SLEEF_OBJ"
    cc -std=c11 -O2 -g0 -fPIC -I"$SLEEF_SRC/include" \
        -c "$SLEEF_SHIM" -o "$SLEEF_OBJ"
fi

RT="$BASE/lume-native/liblume_rt.so"
ZIG_OBJ="$BASE/scratch/lume_rt.o"
if [ ! -s "$RT" ] || [ "$ROOT_DIR/core/native/lume_rt.zig" -nt "$RT" ] || \
   [ "$SZ_OBJ" -nt "$RT" ] || [ "$SLEEF_OBJ" -nt "$RT" ]; then
    echo "==> 编译 $RT（含 StringZilla + SLEEF）"
    mkdir -p "$(dirname "$RT")"
    export LD_LIBRARY_PATH="$ZIG_ROOT/usr/lib:${LD_LIBRARY_PATH:-}"
    export ZIG_LIB_DIR="$ZIG_ROOT/usr/lib/zig"
    "$ZIG" build-obj -OReleaseFast -fPIC -lc \
        -femit-bin="$ZIG_OBJ" "$ROOT_DIR/core/native/lume_rt.zig"
    cc -shared -o "$RT" "$ZIG_OBJ" "$SZ_OBJ" "$SLEEF_OBJ" -lc -lffi -lm -ldl
fi

# SLEEF shim 通过 dladdr 在 liblume_rt.so 同目录查找 libsleef.so.4 / libtlfloat.so.1。
# 随运行时一起分发，避免依赖系统安装或 LD_LIBRARY_PATH。
for so in libsleef.so libsleef.so.4 libsleef.so.4.0.0 libtlfloat.so libtlfloat.so.1 libtlfloat.so.1.15.0; do
    if [ -e "$SLEEF_SRC/lib/$so" ]; then
        cp -a "$SLEEF_SRC/lib/$so" "$(dirname "$RT")/$so" 2>/dev/null || true
    fi
done

echo "LUME_MLIR_BIN=$OFFICIAL/bin"
echo "LD_LIBRARY_PATH=$LIBDIR"
echo "LUME_MLIR_CAPI=$CAPI"
[ -s "$CAPI" ] && nm -D "$CAPI" | grep -c ' T mlir' | xargs echo 'MLIR C API 符号数:'
