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
# 先试硬编码版本；若镜像已清理，从目录列表里抓最新的同名包并逐个尝试。
resolve_deb_url() {
    pkg="$1"
    fixed="$MIRROR/${pkg}_${VER}_amd64.deb"
    if curl -sIL --max-time 20 -o /dev/null "$fixed" 2>/dev/null; then
        echo "$fixed"; return 0
    fi
    latest=$(curl -sL --max-time 30 "$MIRROR/" 2>/dev/null \
        | grep -oE "${pkg}_[^\"'>]+_amd64\.deb" | sort -u | tail -1)
    if [ -n "$latest" ]; then echo "$MIRROR/$latest"; return 0; fi
    echo "$fixed"  # 让 curl -f 报出可读错误
}
for pkg in libllvm23 libmlir-23 libmlir-23-dev; do
    if [ ! -s "$pkg.deb" ]; then
        url=$(resolve_deb_url "$pkg")
        curl -fLs --retry 3 --max-time 300 -o "$pkg.deb" "$url"
    fi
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
# 候选 URL 按序探测，第一个 200 的下载；避免镜像清理旧版本导致 curl -f 直接 exit 22。
# mirrors: USTC 优先，TUNA 兜底。
ensure_ubuntu_dep() {
    name="$1"; pattern="$2"; shift 2
    urls=("$@")
    if [ ! -s "$BASE/$name.deb" ]; then
        got=0
        for url in "${urls[@]}"; do
            if curl -fLs --retry 2 --max-time 120 -o "$BASE/$name.deb.part" "$url" 2>/dev/null; then
                mv -f "$BASE/$name.deb.part" "$BASE/$name.deb"
                got=1
                break
            fi
        done
        rm -f "$BASE/$name.deb.part"
        if [ "$got" -eq 0 ]; then
            echo "WARN: $name 所有候选 URL 均下载失败，跳过（软依赖）" >&2
            return 0
        fi
    fi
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
        dest="$LIBDIR/$(basename "$f")"
        [ -e "$dest" ] || [ -L "$dest" ] || ln -sf "$f" "$dest"
    done < <(find "$BASE/mlir-root/usr/lib" -name "$pattern" 2>/dev/null)
}
USTC='https://mirrors.ustc.edu.cn/ubuntu/pool'
TUNA='https://mirrors.tuna.tsinghua.edu.cn/ubuntu/pool'
ensure_ubuntu_dep libedit2 'libedit.so.2' \
  "$USTC/main/libe/libedit/libedit2_3.1-20230828-1build1_amd64.deb" \
  "$TUNA/main/libe/libedit/libedit2_3.1-20230828-1build1_amd64.deb"
ensure_ubuntu_dep libz3-4 'libz3.so.4' \
  "$USTC/universe/z/z3/libz3-4_4.13.3-1build1_amd64.deb" \
  "$TUNA/universe/z/z3/libz3-4_4.13.3-1build1_amd64.deb"
ensure_ubuntu_dep libxml2 'libxml2.so.2' \
  "$USTC/main/libx/libxml2/libxml2_2.9.14+dfsg-1.3ubuntu3_amd64.deb" \
  "$TUNA/main/libx/libxml2/libxml2_2.9.14+dfsg-1.3ubuntu3_amd64.deb"
# libicu74 的 74.2-1ubuntu3.1 已被 USTC 清理，用现存 .2；两个镜像都列作候选。
ensure_ubuntu_dep libicu74 'libicu*.so.74' \
  "$USTC/main/i/icu/libicu74_74.2-1ubuntu3.2_amd64.deb" \
  "$TUNA/main/i/icu/libicu74_74.2-1ubuntu3.2_amd64.deb" \
  "$USTC/main/i/icu/libicu74_74.2-1ubuntu3_amd64.deb" \
  "$TUNA/main/i/icu/libicu74_74.2-1ubuntu3_amd64.deb"

echo "CAPI 静态库目录: $LIBDIR"
ls "$LIBDIR"/libMLIRCAPI*.a | head -5
