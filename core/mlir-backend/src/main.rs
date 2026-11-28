//! Lume MLIR 后端。
//!
//! 接收 Kotlin 前端生成的 MLIR 文本，用本机 MLIR 23 工具链完成：
//!   1) 解析 + verifier 验证
//!   2) 降级：scf -> cf, arith/cf/func -> LLVM dialect
//!   3) mlir-translate 生成 LLVM IR
//!   4) 可选：lli JIT 执行，返回 @main 的 i64 作为进程退出码
//!
//! 用法：
//!   lume-mlir-backend <input.mlir> [--out <dir>] [--run] [--verify-only]

use anyhow::{bail, Context, Result};
use std::env;
use std::fs;
use std::io::Write;
use std::path::{Path, PathBuf};
use std::process::{Command, Stdio};

/// 本机本地解压的 MLIR 23 工具链（见 tools/setup-mlir.sh）。
const DEFAULT_MLIR_BIN: &str =
    "/home/myth/WorkBuddy/tmp/LumeLang/mlir-root/usr/lib/llvm-23/bin";

/// MLIR 降级管线：先把结构化控制流摊平，再全部降到 LLVM dialect。
const LOWERING_PIPELINE: &str = concat!(
    "builtin.module(",
    "convert-scf-to-cf,",
    "convert-arith-to-llvm,",
    "convert-cf-to-llvm,",
    "convert-func-to-llvm,",
    "reconcile-unrealized-casts",
    ")"
);

fn tool(name: &str) -> PathBuf {
    if let Ok(dir) = env::var("LUME_MLIR_BIN") {
        let path = Path::new(&dir).join(name);
        if path.is_file() {
            return path;
        }
    }
    let path = Path::new(DEFAULT_MLIR_BIN).join(name);
    if path.is_file() {
        return path;
    }
    PathBuf::from(name)
}

fn run_with_input(tool_path: &Path, args: &[&str], input: &str) -> Result<String> {
    let mut cmd = Command::new(tool_path);
    cmd.args(args)
        .stdin(Stdio::piped())
        .stdout(Stdio::piped())
        .stderr(Stdio::piped());

    // 本地解压的 MLIR 需要额外库搜索路径。
    let lib_dir = format!("{}/../lib", DEFAULT_MLIR_BIN);
    let existing = env::var("LD_LIBRARY_PATH").unwrap_or_default();
    cmd.env("LD_LIBRARY_PATH", format!("{lib_dir}:{existing}"));

    let mut child = cmd
        .spawn()
        .with_context(|| format!("无法启动 {}", tool_path.display()))?;
    child
        .stdin
        .take()
        .context("无法打开子进程 stdin")?
        .write_all(input.as_bytes())?;
    let output = child.wait_with_output()?;
    if !output.status.success() {
        bail!(
            "{} {} 失败:\n{}",
            tool_path.display(),
            args.join(" "),
            String::from_utf8_lossy(&output.stderr)
        );
    }
    Ok(String::from_utf8(output.stdout)?.trim_end().to_string() + "\n")
}

fn run_lli(ir_path: &Path) -> Result<i32> {
    let status = Command::new(env::var("LUME_LLI").unwrap_or_else(|_| "lli".into()))
        .arg(ir_path)
        .status()
        .with_context(|| "无法执行 lli")?;
    Ok(status.code().unwrap_or(-1))
}

fn main() -> Result<()> {
    let args: Vec<String> = env::args().skip(1).collect();
    if args.is_empty() || args[0] == "--help" {
        println!("用法: lume-mlir-backend <input.mlir> [--out <dir>] [--run] [--verify-only]");
        return Ok(());
    }

    let input = PathBuf::from(&args[0]);
    let mlir = fs::read_to_string(&input)
        .with_context(|| format!("无法读取 {}", input.display()))?;
    let out_dir = args
        .iter()
        .position(|a| a == "--out")
        .and_then(|i| args.get(i + 1))
        .map(PathBuf::from)
        .unwrap_or_else(|| {
            input
                .parent()
                .filter(|p| !p.as_os_str().is_empty())
                .map(Path::to_path_buf)
                .unwrap_or_else(|| PathBuf::from("."))
        });
    fs::create_dir_all(&out_dir)?;
    let stem = input.file_stem().unwrap_or_default().to_string_lossy();

    // 1. 解析 + 验证（mlir-opt 默认会跑 verifier）
    let verified = run_with_input(&tool("mlir-opt"), &[], &mlir)?;
    eprintln!("[lume-mlir] verifier 通过");

    if args.iter().any(|a| a == "--verify-only") {
        print!("{verified}");
        return Ok(());
    }

    // 2. 降级到 LLVM dialect
    let pipeline_flag = format!("--pass-pipeline={LOWERING_PIPELINE}");
    let lowered = run_with_input(&tool("mlir-opt"), &[&pipeline_flag], &mlir)?;
    let lowered_path = out_dir.join(format!("{stem}.lowered.mlir"));
    fs::write(&lowered_path, &lowered)?;
    eprintln!("[lume-mlir] LLVM dialect -> {}", lowered_path.display());

    // 3. 转成 LLVM IR
    let llvm_ir = run_with_input(&tool("mlir-translate"), &["--mlir-to-llvmir"], &lowered)?;
    let ir_path = out_dir.join(format!("{stem}.ll"));
    fs::write(&ir_path, &llvm_ir)?;
    eprintln!("[lume-mlir] LLVM IR -> {}", ir_path.display());

    // 4. 可选 JIT 执行
    if args.iter().any(|a| a == "--run") {
        let code = run_lli(&ir_path)?;
        eprintln!("[lume-mlir] @main 返回值 = {code}");
        println!("{code}");
    } else {
        print!("{llvm_ir}");
    }
    Ok(())
}
