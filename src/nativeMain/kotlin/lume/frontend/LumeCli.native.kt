package lume.frontend

import kotlin.system.exitProcess
import kotlinx.cinterop.toKString
import platform.posix.getenv

private fun jsonString(value: String): String = buildString {
    append('"')
    for (c in value) when (c) {
        '"' -> append("\\\"")
        '\\' -> append("\\\\")
        '\n' -> append("\\n")
        '\r' -> append("\\r")
        '\t' -> append("\\t")
        else -> if (c < ' ') append("\\u%04x".format(c.code)) else append(c)
    }
    append('"')
}

private fun env(name: String): String? = getenv(name)?.toKString()?.takeIf { it.isNotBlank() }

private fun defaultNativeDir(): String =
    env("LUME_NATIVE_LIB_DIR") ?: run {
        val home = env("HOME") ?: env("USERPROFILE") ?: "."
        "$home/WorkBuddy/tmp/LumeLang/lume-native"
    }

/** Kotlin/Native 版 LumeC CLI，不依赖 JVM 与 Panama。 */
fun main(args: Array<String>) {
    if (args.isEmpty() || args[0] in setOf("-h", "--help")) {
        println(
            """
            用法: LumeC <file.lux> [选项]
              --main <fn>      指定入口函数（默认第一个函数）
              -o <file.mlir>   输出生成的 MLIR
              --out <dir>      输出 lowered MLIR / LLVM IR
              --emit-only      只到 MLIR 生成阶段，不调用 MLIR C API
              --dump-gpu-module <file> 导出 @gpu.kernel 的独立 gpu.module MLIR
              --no-bounds-check 关闭数组下标 cf.assert（默认开启，静态可证安全会自动消除）
              --mlir-lib <lib> liblume-mlir-capi 路径
              --runtime-info   打印运行时信息后退出
              --json           与 --runtime-info 配合输出单行 JSON
            """.trimIndent()
        )
        exitProcess(2)
    }

    val path = args.first()
    val source = try {
        NativeFiles.readText(path)
    } catch (e: Exception) {
        println("文件不存在或不可读: $path (${e.message})")
        exitProcess(2)
    }

    fun option(name: String): String? {
        val i = args.indexOf(name)
        return if (i >= 0) args.getOrNull(i + 1) else null
    }

    val entry = option("--main")
    val mlirOutput = option("-o")
    val outDir = option("--out")
    val gpuModuleOutput = option("--dump-gpu-module")
    val emitOnly = "--emit-only" in args || gpuModuleOutput != null
    val boundsCheck = "--no-bounds-check" !in args
    val nativeDir = defaultNativeDir()
    val mlirLib = option("--mlir-lib") ?: "$nativeDir/liblume-mlir-capi.so"

    try {
        val pipeline = LumePipeline(mlirLib)
        if (emitOnly) {
            val tokens = pipeline.lex(source)
            val module = pipeline.parse(tokens)
            val info = pipeline.analyze(module)
            val mlir = pipeline.emit(module, info, entry, boundsCheck)
            if (gpuModuleOutput != null) {
                NativeFiles.writeText(gpuModuleOutput, pipeline.lastGpuModule)
                System.err.println("[LumeC] GPU module -> $gpuModuleOutput")
                return
            }
            if (mlirOutput != null) NativeFiles.writeText(mlirOutput, mlir) else println(mlir)
            return
        }

        // native 版本运行时已静态链接进可执行文件，libraryPath 只作为 JIT 兼容字段保留。
        val rt = LumeRt("")
        try {
            rt.start()
            if ("--runtime-info" in args) {
                val backends = rt.gpuBackends()
                val active = rt.gpuActive().label
                val found = if (backends.isEmpty()) "none" else backends.joinToString { it.label }
                val szVersion = rt.stringVersion()
                val szCaps = rt.stringCaps()
                val sin05 = rt.math("sin", 0.5)
                val exp1 = rt.math("exp", 1.0)
                val find = rt.find("hello lume", "lume")
                val count = rt.count("aaa", "aa")
                val utf8 = rt.utf8Count("你好")
                if ("--json" in args) {
                    println(
                        buildString {
                            append('{')
                            append("\"rt_version\":\"0.1.0\",")
                            append("\"ffi\":\"libffi\",")
                            append("\"math\":\"libm\",")
                            append("\"gpu_search\":[\"cuda\",\"oneapi\",\"vulkan\"],")
                            append("\"gpu_found\":").append(jsonString(found)).append(',')
                            append("\"gpu_active\":").append(jsonString(active)).append(',')
                            append("\"gpu_cuda_api_ready\":").append(rt.gpuCudaApiReady()).append(',')
                            append("\"gpu_ptx_kernels\":").append(rt.gpuPtxKernels()).append(',')
                            append("\"stringzilla\":").append(jsonString(szVersion)).append(',')
                            append("\"stringzilla_caps\":\"0x").append(szCaps.toString(16)).append("\",")
                            append("\"math_sin_0_5\":").append(sin05).append(',')
                            append("\"math_exp_1\":").append(exp1).append(',')
                            append("\"math_backend\":").append(jsonString(rt.mathBackend())).append(',')
                            append("\"math_sleef_ready\":").append(rt.mathSleefReady()).append(',')
                            append("\"math_sleef_selftest\":").append(rt.mathSleefSelftest()).append(',')
                            append("\"array_dot_selftest\":").append(rt.dotSelftest()).append(',')
                            append("\"str_find\":").append(find).append(',')
                            append("\"str_count\":").append(count).append(',')
                            append("\"str_utf8_count\":").append(utf8).append(',')
                            append("\"log_dropped\":").append(rt.droppedLogs()).append(',')
                            append("\"log_filtered\":").append(rt.filteredLogs()).append(',')
                            append("\"last_error\":").append(jsonString(rt.lastError()))
                            append('}')
                        }
                    )
                } else {
                    println("mode        : kotlin/native")
                    println("GPU search  : cuda -> oneapi -> vulkan")
                    println("GPU found   : $found")
                    println("GPU active  : $active")
                    println("math.sin    : $sin05")
                    println("math.exp    : $exp1")
                    println("math backend: ${rt.mathBackend()} ready=${rt.mathSleefReady()} selftest=${rt.mathSleefSelftest()}")
                    println("stringzilla : $szVersion (caps=0x${szCaps.toString(16)})")
                    println("str.find    : $find  str.count=$count  utf8=$utf8")
                    println("log.dropped : ${rt.droppedLogs()}")
                    println("last error  : ${rt.lastError()}")
                }
                return
            }

            val result = pipeline.compile(source, entry, outDir, rt, boundsCheck)
            if (mlirOutput != null) NativeFiles.writeText(mlirOutput, result.mlir)
            println("[LumeC] 生命周期完成，GPU=${result.gpuBackend.label}，${Stage.EXECUTE.label} 返回 ${result.value}")
            println(result.value)
        } finally {
            rt.close()
        }
    } catch (e: CompileException) {
        println("编译失败 ${e.stage.label}: ${e.message}")
        exitProcess(1)
    } catch (e: Exception) {
        println("编译失败: ${e.message}")
        exitProcess(1)
    }
}
