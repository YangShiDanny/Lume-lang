package lume.frontend

import java.io.File
import kotlin.system.exitProcess

/** LumeC 开发版 CLI：走完整生命周期，最终把入口函数返回值写到 stdout。 */
fun main(args: Array<String>) {
    if (args.isEmpty() || args[0] in setOf("-h", "--help")) {
        System.err.println(
            """
            用法: LumeC <file.lux> [选项]
              --main <fn>      指定入口函数（默认第一个函数）
              -o <file.mlir>   输出生成的 MLIR
              --out <dir>      输出 lowered MLIR / LLVM IR
              --emit-only      只到 MLIR 生成阶段，不调用 MLIR C API
              --mlir-lib <so>  liblume-mlir-capi.so 路径
              --rt-lib <so>    liblume_rt.so 路径（Zig 原生运行时）
              --runtime-info   打印 FFI/GPU/数学/日志运行时信息后退出
            """.trimIndent()
        )
        exitProcess(2)
    }

    val sourceFile = File(args.first())
    if (!sourceFile.exists()) {
        System.err.println("文件不存在: $sourceFile")
        exitProcess(2)
    }

    fun option(name: String): String? {
        val i = args.indexOf(name)
        return if (i >= 0) args.getOrNull(i + 1) else null
    }

    val entry = option("--main")
    val mlirOutput = option("-o")
    val outDir = option("--out")?.let { File(it) }
    val emitOnly = "--emit-only" in args
    val home = System.getenv("HOME")?.takeIf { it.isNotBlank() } ?: System.getProperty("user.home")
    val nativeDir = "$home/WorkBuddy/tmp/LumeLang/lume-native"
    val defaultLib = "$nativeDir/liblume-mlir-capi.so"
    val mlirLib = option("--mlir-lib") ?: defaultLib
    val rtLib = option("--rt-lib") ?: "$nativeDir/liblume_rt.so"

    try {
        val pipeline = LumePipeline(mlirLib)
        val source = sourceFile.readText(Charsets.UTF_8)

        if (emitOnly) {
            val tokens = pipeline.lex(source)
            val module = pipeline.parse(tokens)
            val info = pipeline.analyze(module)
            val mlir = pipeline.emit(module, info, entry)
            if (mlirOutput != null) {
                File(mlirOutput).parentFile?.mkdirs()
                File(mlirOutput).writeText(mlir)
                System.err.println("[LumeC] MLIR -> $mlirOutput")
            } else {
                print(mlir)
            }
            return
        }

        val rt = LumeRt(rtLib)
        try {
            rt.start()
            if ("--runtime-info" in args) {
                val backends = rt.gpuBackends()
                println("Zig runtime : $rtLib")
                println("GPU search  : cuda -> oneapi -> vulkan")
                println("GPU found   : ${if (backends.isEmpty()) "none" else backends.joinToString { it.label }}")
                println("GPU active  : ${rt.gpuActive().label}")
                println("math.sin    : ${rt.math("sin", 0.5)}")
                println("math.exp    : ${rt.math("exp", 1.0)}")
                println("stringzilla : ${rt.stringVersion()} (caps=0x${rt.stringCaps().toString(16)})")
                val hay = "hello lume"
                val needle = "lume"
                println("str.find    : ${rt.find(hay, needle)}  str.count=${rt.count("aaa", "aa")}  utf8=${rt.utf8Count("你好")}")
                println("last error  : ${rt.lastError()}")
                return
            }
            val result = pipeline.compile(source, entry, outDir, rt)
            if (mlirOutput != null) {
                File(mlirOutput).parentFile?.mkdirs()
                File(mlirOutput).writeText(result.mlir)
                System.err.println("[LumeC] MLIR -> $mlirOutput")
            }
            System.err.println("[LumeC] 生命周期完成，GPU=${result.gpuBackend.label}，${Stage.EXECUTE.label} 返回 ${result.value}")
            println(result.value)
        } finally {
            rt.close()
        }
    } catch (e: CompileException) {
        System.err.println("编译失败 ${e.stage.label}: ${e.message}")
        exitProcess(1)
    } catch (e: Exception) {
        System.err.println("编译失败: ${e.message}")
        exitProcess(1)
    }
}
