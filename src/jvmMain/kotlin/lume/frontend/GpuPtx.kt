package lume.frontend

import java.io.File

/**
 * GPU 阶段 2：离线 PTX codegen。
 *
 * 链路（已从本地 MLIR 23 + LLVM 23 实测）：
 *   gpu.module MLIR
 *     -> mlir-opt --convert-gpu-to-nvvm
 *     -> mlir-opt --convert-nvvm-to-llvm --convert-arith-to-llvm --reconcile-unrealized-casts
 *     -> mlir-translate --mlir-to-llvmir
 *     -> llc -mtriple=nvptx64-nvidia-cuda -filetype=asm
 *     -> PTX 文本（.entry / .target sm_x）
 *
 * CUDA Driver 的 cuModuleLoadData 直接吃 PTX 文本，不需要 ptxas，
 * 所以 CI 无 CUDA Toolkit 也能验证 codegen 正确性。
 *
 * 工具路径优先级：环境变量 LUME_MLIR_BIN > $HOME/WorkBuddy/tmp/LumeLang/LLVM-23.1.5-Linux-X64/bin > PATH。
 */
object GpuPtx {

    class PtxException(message: String) : Exception(message)

    private val binDir: String
        get() = System.getenv("LUME_MLIR_BIN")
            ?.takeIf { it.isNotBlank() }
            ?: (System.getenv("HOME")?.takeIf { it.isNotBlank() } ?: System.getProperty("user.home"))
                .let { "$it/WorkBuddy/tmp/LumeLang/LLVM-23.1.5-Linux-X64/bin" }

    private fun tool(name: String): String {
        val local = File(binDir, name)
        if (local.exists()) return local.absolutePath
        return name // 交给 PATH 解析
    }

    private fun run(vararg cmd: String): String {
        val p = ProcessBuilder(*cmd).redirectErrorStream(true).start()
        val out = p.inputStream.bufferedReader(Charsets.UTF_8).readText()
        val rc = p.waitFor()
        if (rc != 0) throw PtxException("${cmd.first()} 退出码 $rc: ${out.takeLast(800)}")
        return out
    }

    private fun invoke(input: File, output: File, tool: String, vararg args: String) {
        val cmd = listOf(tool(tool)) + args + listOf(input.absolutePath, "-o", output.absolutePath)
        run(*cmd.toTypedArray())
    }

    /**
     * mlir-translate --mlir-to-llvmir 只翻译顶层 module 里的 LLVM 函数；
     * gpu.module 嵌套的函数会被跳过，得到空 LLVM IR。降级后必须把 gpu.module
     * 包裹拆掉，让 llvm.func @lume_kernel（带 nvvm.kernel 属性）暴露到顶层。
     */
    private fun unwrapGpuModule(text: String): String {
        val lines = text.lines()
        val start = lines.indexOfFirst { it.trim().startsWith("gpu.module ") }
            .takeIf { it >= 0 } ?: throw PtxException("降级结果里没有 gpu.module")
        var depth = 0
        var end = -1
        for (i in start until lines.size) {
            depth += lines[i].count { it == '{' } - lines[i].count { it == '}' }
            if (depth == 0 && i > start) { end = i; break }
        }
        if (end < 0) throw PtxException("降级结果里 gpu.module 未闭合")
        return buildString {
            appendLine("module {")
            for (i in start + 1 until end) appendLine(lines[i])
            appendLine("}")
        }
    }

    /** 把一段独立的 gpu.module MLIR 编译成 PTX；中间文件留在 workDir 便于排查。 */
    fun codegen(gpuMlir: String, workDir: File): File {
        workDir.mkdirs()
        val src = File(workDir, "kernel_gpu.mlir").apply { writeText(gpuMlir) }
        val nvvm = File(workDir, "kernel_nvvm.mlir")
        val llvm = File(workDir, "kernel_llvm.mlir")
        val unwrapped = File(workDir, "kernel_unwrapped.mlir")
        val ir = File(workDir, "kernel.ll")
        val ptx = File(workDir, "kernel.ptx")

        invoke(src, nvvm, "mlir-opt", "--convert-gpu-to-nvvm")
        invoke(nvvm, llvm, "mlir-opt", "--convert-nvvm-to-llvm", "--convert-arith-to-llvm",
            "--reconcile-unrealized-casts")
        unwrapped.writeText(unwrapGpuModule(llvm.readText()))
        invoke(unwrapped, ir, "mlir-translate", "--mlir-to-llvmir")

        val llcArgs = listOf(tool("llc"), "-mtriple=nvptx64-nvidia-cuda", "-filetype=asm",
            ir.absolutePath, "-o", ptx.absolutePath)
        run(*llcArgs.toTypedArray())

        val text = ptx.readText()
        if (!text.contains(".entry") || !text.contains(".target sm_")) {
            throw PtxException("生成的 PTX 缺少 .entry/.target sm_ 标记")
        }
        return ptx
    }
}
