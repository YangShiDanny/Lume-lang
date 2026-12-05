# 为 Windows/mingwX64 构建 liblume_rt.a 与 liblume-mlir-capi.dll。
# 依赖 MSYS2 UCRT：gcc/ar/libffi；LLVM 与 Zig 通过 gh-proxy 下载。
$ErrorActionPreference = 'Stop'

$Root = Split-Path -Parent $PSScriptRoot
$Base = if ($env:LUME_BUILD_BASE) { $env:LUME_BUILD_BASE } else { Join-Path $HOME 'WorkBuddy\tmp\LumeLang' }
$Out = if ($env:LUME_NATIVE_LIB_DIR) { $env:LUME_NATIVE_LIB_DIR } else { Join-Path $Root 'build\native' }
New-Item -ItemType Directory -Force -Path $Base, $Out | Out-Null

$llvmDir = Join-Path $Base 'clang+llvm-23.1.5-x86_64-pc-windows-msvc'
if (-not (Test-Path (Join-Path $llvmDir 'lib'))) {
    Write-Host '==> 下载官方 LLVM 23.1.5 (Windows x64)'
    $pkg = Join-Path $Base 'clang+llvm-23.1.5-x86_64-pc-windows-msvc.tar.xz'
    Invoke-WebRequest -Uri 'https://gh-proxy.com/https://github.com/llvm/llvm-project/releases/download/llvmorg-23.1.5/clang+llvm-23.1.5-x86_64-pc-windows-msvc.tar.xz' -OutFile $pkg
    tar -xf $pkg -C $Base
}
$libDir = Join-Path $llvmDir 'lib'

$zig = if ($env:LUME_ZIG) { $env:LUME_ZIG } else { Join-Path $Base 'zig-root\zig.exe' }
if (-not (Test-Path $zig)) {
    # Zig 0.17.1 已从 GitHub 迁到 Codeberg，release 页无预编译包；
    # 预编译包只在 ziglang.org/download。优先 gh-proxy，404 时降级官方源。
    $zigVer = '0.17.1'
    Write-Host "==> 下载 Zig $zigVer (Windows x64)"
    $zipName = "zig-x86_64-windows-$zigVer.zip"
    $zip = Join-Path $Base $zipName
    $mirror = "https://gh-proxy.com/https://github.com/ziglang/zig/releases/download/$zigVer/$zipName"
    $official = "https://ziglang.org/download/$zigVer/$zipName"
    $downloaded = $false
    try {
        Invoke-WebRequest -Uri $mirror -OutFile $zip -ErrorAction Stop
        $downloaded = $true
    } catch {
        Write-Host '    gh-proxy 无预编译包（404），降级 ziglang.org 官方源'
        Remove-Item -Path $zip -ErrorAction SilentlyContinue
    }
    if (-not $downloaded) {
        Invoke-WebRequest -Uri $official -OutFile $zip -ErrorAction Stop
    }
    Expand-Archive -Path $zip -DestinationPath (Join-Path $Base 'zig-root') -Force
    $zig = Get-ChildItem -Path (Join-Path $Base 'zig-root') -Filter zig.exe -Recurse | Select-Object -First 1 -ExpandProperty FullName
}

Write-Host '==> 编译 liblume_rt.a'
# 用参数数组 splatting，避免反引号续行在 CRLF/LF 混用时的解析歧义。
$zigArgs = @(
    'build-obj'
    '-target', 'x86_64-windows-gnu'
    '-OReleaseFast', '-fPIC', '-lc'
    "-femit-bin=$Out\lume_rt.o"
    (Join-Path $Root 'core\native\lume_rt.zig')
)
& $zig @zigArgs
if ($LASTEXITCODE) { exit $LASTEXITCODE }

$gccArgs = @(
    '-std=c11', '-O2', '-g0', '-fPIC'
    "-I$Root\core\native\vendor\stringzilla\c"
    "-I$Root\core\native\vendor\stringzilla\include"
    '-c', (Join-Path $Root 'core\native\lume_stringzilla_shim.c')
    '-o', "$Out\lume_stringzilla_shim.o"
)
& gcc @gccArgs
if ($LASTEXITCODE) { exit $LASTEXITCODE }

Remove-Item -Force "$Out\liblume_rt.a" -ErrorAction SilentlyContinue
& ar rcs "$Out\liblume_rt.a" "$Out\lume_rt.o" "$Out\lume_stringzilla_shim.o"
if ($LASTEXITCODE) { exit $LASTEXITCODE }

Write-Host '==> 编译 liblume-mlir-capi.dll'
$capi = Get-ChildItem -Path $libDir -Filter 'libMLIRCAPI*.a' -ErrorAction SilentlyContinue
$engine = Get-ChildItem -Path $libDir -Filter 'libMLIRExecutionEngine*.a' -ErrorAction SilentlyContinue
$libs = @($capi + $engine | Select-Object -ExpandProperty FullName)
if (-not $libs) { throw "未找到 MLIR C API 静态库: $libDir" }
$rsp = Join-Path $Base 'lume-capi-libs.rsp'
Set-Content -Path $rsp -Value $libs

$clangArgs = @(
    '-shared', '-o', "$Out\liblume-mlir-capi.dll"
    '-Wl,--whole-archive', "@$rsp", '-Wl,--no-whole-archive'
    "-L$libDir", '-lMLIR', '-lLLVM'
    "-Wl,--out-implib,$Out\liblume-mlir-capi.dll.a"
)
& clang++ @clangArgs
if ($LASTEXITCODE) { exit $LASTEXITCODE }

Copy-Item (Join-Path $Root 'LICENSE') $Out -Force
Copy-Item (Join-Path $Root 'THIRD_PARTY_NOTICES.md') $Out -Force
New-Item -ItemType Directory -Force -Path (Join-Path $Out 'licenses') | Out-Null
Copy-Item (Join-Path $Root 'licenses\*') (Join-Path $Out 'licenses') -Force

Write-Host "native libs -> $Out"
Get-ChildItem $Out | Select-Object Name, Length
