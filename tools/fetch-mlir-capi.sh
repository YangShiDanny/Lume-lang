#!/usr/bin/env bash
# 仅为 CI/Linux 准备 MLIR C API 静态库（libmlir-23-dev，来自清华 apt 镜像）。
# 官方 LLVM release tarball 不含 libMLIRCAPI*.a，故必须走 apt 包。
# 与 setup-mlir.sh 的 apt 段等价，但不掺入 Arch 专有的 Zig/pacman 逻辑，
# 因此可在干净的 ubuntu-latest runner 上运行。无需 root。
set -euo pipefail

BASE="${LUME_BUILD_BASE:-$HOME/WorkBuddy/tmp/LumeLang}"
VER='23.1.6~++20261116013850+5b10d2d74929-1~exp1~20261116133903.98'
MIRROR='https://mirrors.tuna.tsinghua.edu.cn/llvm-apt/noble/pool/main/l/llvm-toolchain-23'
LIBDIR="$BASE/mlir-root/usr/lib/llvm-23/lib"
mkdir -p "$BASE" "$LIBDIR"

echo "==> 下载并解包 LLVM-23 apt 库（libllvm23 / libmlir-23 / libmlir-23-dev）"
cd "$BASE"
for pkg in libllvm23 libmlir-23 libmlir-23-dev; do
    [ -s "$pkg.deb" ] || curl -fLs --retry 3 -o "$pkg.deb" "$MIRROR/${pkg}_${VER}_amd64.deb"
    if [ ! -d "extract-$pkg" ]; then
        mkdir -p "extract-$pkg"
        ( cd "extract-$pkg" && ar x "../$pkg.deb" )
        data=$(find "extract-$pkg" -maxdepth 1 -name 'data.tar*' | head -1)
        case "$data" in
          *.zst) tar --zstd -xf "$data" -C mlir-root ;;
          *.xz)  tar -xJf "$data" -C mlir-root ;;
          *.gz)  tar -xzf "$data" -C mlir-root ;;
        esac
    fi
done

# libllvm23 的 .so 在 usr/lib/x86_64-linux-gnu，而 libMLIR.so 的 RUNPATH 指向 llvm-23/lib。
for f in "$BASE"/mlir-root/usr/lib/*/libLLVM.so.*; do
    [ -e "$f" ] || continue
    ln -sf "$f" "$LIBDIR/$(basename "$f")"
done
[ -e "$LIBDIR/libLLVM.so" ] || {
    target=$(find "$LIBDIR" -maxdepth 1 -name 'libLLVM.so.*' | head -1)
    [ -n "$target" ] && ln -sf "$target" "$LIBDIR/libLLVM.so"
}

# apt 版 libLLVM 依赖 Ubuntu 的 libedit/libz3/libxml2/libicu，CI runner 上未必齐全。
ensure_ubuntu_dep() {
    name="$1"; url="$2"; pattern="$3"
    [ -s "$BASE/$name.deb" ] || curl -fLs --retry 3 -o "$BASE/$name.deb" "$url"
    if [ ! -d "$BASE/extract-$name" ]; then
        mkdir -p "$BASE/extract-$name"
        ( cd "$BASE/extract-$name" && ar x "../$name.deb" )
        data=$(find "$BASE/extract-$name" -maxdepth 1 -name 'data.tar*' | head -1)
        case "$data" in
          *.zst) tar --zstd -xf "$data" -C "$BASE/mlir-root" ;;
          *.xz)  tar -xJf "$data" -C "$BASE/mlir-root" ;;
          *.gz)  tar -xzf "$data" -C "$BASE/mlir-root" ;;
        esac
    fi
    while IFS= read -r f; do
        ln -sf "$f" "$LIBDIR/$(basename "$f")"
    done < <(find "$BASE/mlir-root/usr/lib" -name "$pattern" 2>/dev/null)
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

echo "CAPI 静态库目录: $LIBDIR"
ls "$LIBDIR"/libMLIRCAPI*.a | head -5
