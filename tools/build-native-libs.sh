#!/usr/bin/env bash
# 为 Kotlin/Native 构建 liblume_rt.a 与 liblume-mlir-capi.so/.dylib。
# Linux/macOS 用；下载统一走 gh-proxy 镜像；无需 root。
set -euo pipefail

ROOT="$(cd "$(dirname "$0")/.." && pwd)"
BASE="${LUME_BUILD_BASE:-$HOME/WorkBuddy/tmp/LumeLang}"
OUT="${LUME_NATIVE_LIB_DIR:-$ROOT/build/native}"
mkdir -p "$BASE" "$OUT" "$BASE/scratch"
export TMPDIR="$BASE/scratch"

UNAME="$(uname -s)"
case "$UNAME" in
  Linux)  PLATFORM=linux;  LLVM_PKG=LLVM-23.1.5-Linux-X64.tar.xz; LLVM_DIR=LLVM-23.1.5-Linux-X64; CAPI_NAME=liblume-mlir-capi.so ;;
  Darwin) PLATFORM=macos;  LLVM_PKG=LLVM-23.1.5-macOS-ARM64.tar.xz; LLVM_DIR=LLVM-23.1.5-macOS-ARM64; CAPI_NAME=liblume-mlir-capi.dylib ;;
  *) echo "不支持的平台: $UNAME（Windows 请用 build-native-libs.ps1）" >&2; exit 1 ;;
esac

LLVM_ROOT="${LUME_LLVM_ROOT:-$BASE/$LLVM_DIR}"
if [ ! -d "$LLVM_ROOT/lib" ]; then
  echo "==> 下载官方 LLVM 23.1.5 ($PLATFORM)"
  curl -fL --retry 3 --connect-timeout 20 \
    -o "$BASE/$LLVM_PKG" \
    "https://gh-proxy.com/https://github.com/llvm/llvm-project/releases/download/llvmorg-23.1.5/$LLVM_PKG"
  tar -xf "$BASE/$LLVM_PKG" -C "$BASE"
fi
LIBDIR="$LLVM_ROOT/lib"

if [ -n "${LUME_ZIG:-}" ] && [ -x "$LUME_ZIG" ]; then
  ZIG="$LUME_ZIG"
else
  ZIG="$BASE/zig-root/usr/bin/zig"
  if [ ! -x "$ZIG" ]; then
    # Zig 0.17.1 已从 GitHub 迁到 Codeberg，release 页无预编译二进制；
    # 预编译包只在 ziglang.org/download。先试 gh-proxy（镜像若有则命中），404 降级官方直链。
    ZIG_VER="0.17.1"
    echo "==> 下载 Zig $ZIG_VER"
    case "$PLATFORM" in
      linux) ZIG_PKG=zig-x86_64-linux-$ZIG_VER.tar.xz ;;
      macos) ZIG_PKG=zig-aarch64-macos-$ZIG_VER.tar.xz ;;
    esac
    MIRROR_URL="https://gh-proxy.com/https://github.com/ziglang/zig/releases/download/$ZIG_VER/$ZIG_PKG"
    OFFICIAL_URL="https://ziglang.org/download/$ZIG_VER/$ZIG_PKG"
    if ! curl -fLs --retry 2 --max-time 300 -o "$BASE/$ZIG_PKG" "$MIRROR_URL" 2>/dev/null; then
      echo "    gh-proxy 无预编译包（404），降级 ziglang.org 官方源"
      curl -fL --retry 3 --max-time 600 -o "$BASE/$ZIG_PKG" "$OFFICIAL_URL"
    fi
    mkdir -p "$BASE/zig-root"
    tar -xf "$BASE/$ZIG_PKG" -C "$BASE/zig-root" --strip-components=1
    # 官方 tarball 把 zig 放在 zig-root 顶层，Arch/apt 包放在 zig-root/usr/bin。
    # 下载成功但硬编码路径失败是本次 CI 的根因，这里统一递归查找。
    ZIG=$(find "$BASE/zig-root" -maxdepth 4 -type f -name zig -print 2>/dev/null | head -1 || true)
    if [ -z "$ZIG" ]; then
      echo "解压后未找到 zig 可执行文件: $BASE/zig-root" >&2
      exit 1
    fi
    chmod +x "$ZIG" 2>/dev/null || true
  fi
fi
if [ ! -x "$ZIG" ]; then
  echo "zig 不可执行: $ZIG" >&2
  exit 1
fi
# 官方 tarball: <zig 目录>/lib/std/std.zig；Arch/apt: <zig 目录>/../lib/zig/std/std.zig。
# 逐个候选探测，避免把 ZIG_LIB_DIR 指到错误目录后报晦涩的编译错误。
ZIG_DIR="$(dirname "$ZIG")"
ZIG_LIB_DIR=""
for cand in "$ZIG_DIR/lib" "$ZIG_DIR/lib/zig" "$ZIG_DIR/../lib/zig" "$ZIG_DIR/../../lib/zig"; do
  if [ -f "$cand/std/std.zig" ]; then
    ZIG_LIB_DIR="$cand"
    break
  fi
done
if [ -z "$ZIG_LIB_DIR" ]; then
  echo "未找到 Zig 标准库目录（std/std.zig），ZIG=$ZIG" >&2
  exit 1
fi
export ZIG_LIB_DIR
export PATH="$ZIG_DIR:$PATH"

echo "==> 编译 liblume_rt.a"
"$ZIG" build-obj -OReleaseFast -fPIC -lc \
  -femit-bin="$OUT/lume_rt.o" "$ROOT/core/native/lume_rt.zig"
cc -std=c11 -O2 -g0 -fPIC \
  -I"$ROOT/core/native/vendor/stringzilla/c" \
  -I"$ROOT/core/native/vendor/stringzilla/include" \
  -c "$ROOT/core/native/lume_stringzilla_shim.c" \
  -o "$OUT/lume_stringzilla_shim.o"
cc -std=c11 -O2 -g0 -fPIC \
  -I"$ROOT/core/native/vendor/sleef/include" \
  -c "$ROOT/core/native/lume_sleef_shim.c" \
  -o "$OUT/lume_sleef_shim.o"
rm -f "$OUT/liblume_rt.a"
ar rcs "$OUT/liblume_rt.a" "$OUT/lume_rt.o" "$OUT/lume_stringzilla_shim.o" "$OUT/lume_sleef_shim.o"

# SLEEF 动态库随 native 产物分发（仅 Linux x86_64；macOS 走标量回落）。
if [ "$PLATFORM" = linux ]; then
  for so in libsleef.so libsleef.so.4 libsleef.so.4.0.0 \
            libtlfloat.so libtlfloat.so.1 libtlfloat.so.1.15.0; do
    [ -e "$ROOT/core/native/vendor/sleef/lib/$so" ] && \
      cp -a "$ROOT/core/native/vendor/sleef/lib/$so" "$OUT/$so" 2>/dev/null || true
  done
fi

echo "==> 编译 $CAPI_NAME"
# 官方 LLVM release tarball 只有 mlir-opt/mlir-translate 与运行库，不含 libMLIRCAPI*.a。
# CAPI 静态库来自 libmlir-23-dev（setup-mlir.sh 走清华 apt 镜像下载到 mlir-root）。
# Linux 上优先用该 apt 库目录；macOS 无 apt 包，沿用官方 tarball（若有）或报错。
APT_LIBDIR="$BASE/mlir-root/usr/lib/llvm-23/lib"
if [ "$PLATFORM" = linux ] && \
   [ -z "$(find "$LIBDIR" -maxdepth 1 -name 'libMLIRCAPI*.a' -print -quit 2>/dev/null)" ] && \
   [ -n "$(find "$APT_LIBDIR" -maxdepth 1 -name 'libMLIRCAPI*.a' -print -quit 2>/dev/null)" ]; then
  echo "官方 tarball 无 CAPI 静态库，改用 apt 库目录: $APT_LIBDIR"
  LIBDIR="$APT_LIBDIR"
fi
# macOS 的官方 tarball 同样不含 CAPI 静态库；Homebrew llvm@23 带全套 libMLIRCAPI*.a。
if [ "$PLATFORM" = macos ] && \
   [ -z "$(find "$LIBDIR" -maxdepth 1 -name 'libMLIRCAPI*.a' -print -quit 2>/dev/null)" ]; then
  BREW_LIBDIR="$(brew --prefix llvm@23 2>/dev/null || true)/lib"
  if [ -n "$(find "$BREW_LIBDIR" -maxdepth 1 -name 'libMLIRCAPI*.a' -print -quit 2>/dev/null)" ]; then
    echo "官方 tarball 无 CAPI 静态库，改用 Homebrew llvm@23: $BREW_LIBDIR"
    LIBDIR="$BREW_LIBDIR"
  fi
fi
mapfile -t CAPI_LIBS < <(find "$LIBDIR" -maxdepth 1 \
  \( -name 'libMLIRCAPI*.a' -o -name 'libMLIRExecutionEngine*.a' \) -print | sort)
if [ "${#CAPI_LIBS[@]}" -eq 0 ]; then
  echo "未找到 MLIR C API 静态库: $LIBDIR（Linux 请先运行 tools/setup-mlir.sh 获取 apt 版 libmlir-23-dev）" >&2
  exit 1
fi
CXX="${CXX:-clang++}"
if [ "$PLATFORM" = linux ]; then
  "$CXX" -shared -o "$OUT/$CAPI_NAME" \
    -Wl,--whole-archive "${CAPI_LIBS[@]}" -Wl,--no-whole-archive \
    -L"$LIBDIR" -lMLIR -lLLVM \
    -Wl,-rpath,"$LIBDIR" -Wl,--allow-shlib-undefined
else
  "$CXX" -dynamiclib -o "$OUT/$CAPI_NAME" \
    -Wl,-all_load "${CAPI_LIBS[@]}" -Wl,-noall_load \
    -L"$LIBDIR" -lMLIR -lLLVM \
    -Wl,-rpath,"$LIBDIR" -undefined dynamic_lookup
fi

cp "$ROOT/LICENSE" "$ROOT/THIRD_PARTY_NOTICES.md" "$OUT/"
mkdir -p "$OUT/licenses"
cp "$ROOT/licenses/"* "$OUT/licenses/"

echo "native libs -> $OUT"
ls -lh "$OUT" | head -20
