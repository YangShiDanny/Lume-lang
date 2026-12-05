package lume.frontend

import kotlinx.cinterop.ByteVar
import kotlinx.cinterop.CPointed
import kotlinx.cinterop.CPointer
import kotlinx.cinterop.allocArray
import kotlinx.cinterop.memScoped
import kotlinx.cinterop.toKString
import platform.posix.SEEK_END
import platform.posix.fclose
import platform.posix.fopen
import platform.posix.fread
import platform.posix.fseek
import platform.posix.ftell
import platform.posix.fwrite
import platform.posix.mkdir
import platform.posix.rewind

/** 生命周期阶段，严格按顺序推进，失败时标明阶段。 */
enum class Stage(val label: String) {
    LEX("1/10 词法分析"),
    PARSE("2/10 语法分析"),
    ANALYZE("3/10 语义分析"),
    EMIT("4/10 MLIR 生成"),
    VERIFY("5/10 MLIR 验证"),
    LOWER("6/10 方言降级"),
    LLVM_IR("7/10 LLVM IR 翻译"),
    RUNTIME("8/10 Zig 原生运行时初始化"),
    GPU("9/10 GPU 后端探测"),
    EXECUTE("10/10 JIT 执行"),
}

class CompileException(val stage: Stage, message: String) : Exception("[${stage.label}] $message")

data class CompileResult(
    val mlir: String,
    val semantic: SemanticInfo,
    val loweredMlir: String,
    val llvmIr: String,
    val value: Long,
    val gpuBackend: GpuBackend = GpuBackend.NONE,
)

object NativeFiles {
    fun readText(path: String): String {
        val f = fopen(path, "rb") ?: throw IllegalArgumentException("文件不存在: $path")
        try {
            fseek(f, 0, SEEK_END)
            val size = ftell(f)
            rewind(f)
            return memScoped {
                val buf = allocArray<ByteVar>(size + 1)
                val n = fread(buf, 1U, size.toULong(), f).toInt()
                buf[n] = 0
                buf.toKString()
            }
        } finally {
            fclose(f)
        }
    }

    fun writeText(path: String, text: String) {
        mkdirs(path.substringBeforeLast('/', ""))
        val f = fopen(path, "wb") ?: throw IllegalArgumentException("无法写入: $path")
        try {
            memScoped {
                val bytes = text.encodeToByteArray()
                val buf = allocArray<ByteVar>(bytes.size)
                bytes.forEachIndexed { i, b -> buf[i] = b }
                fwrite(buf, 1U, bytes.size.toULong(), f)
            }
        } finally {
            fclose(f)
        }
    }

    fun mkdirs(path: String) {
        if (path.isEmpty() || path == "." || path == "/") return
        val normalized = path.replace('\\', '/')
        var cursor = ""
        for (part in normalized.split('/')) {
            if (part.isEmpty()) continue
            cursor = if (cursor.isEmpty()) part else "$cursor/$part"
            mkdir(cursor, 0x1FFU)
        }
    }
}

/** Kotlin/Native 生命周期驱动，行为与 JVM 版对齐。 */
class LumePipeline(private val mlirLib: String) {

    fun lex(source: String): List<Token> = try {
        Lexer(source).tokenize()
    } catch (e: LexException) {
        throw CompileException(Stage.LEX, e.message ?: "词法错误")
    }

    fun parse(tokens: List<Token>): Module = try {
        Parser(tokens).parseModule()
    } catch (e: ParseException) {
        throw CompileException(Stage.PARSE, e.message ?: "语法错误")
    }

    fun analyze(module: Module): SemanticInfo {
        val (info, diagnostics) = SemanticAnalyzer().analyze(module)
        diagnostics.items.filter { it.severity == Severity.WARNING }.forEach {
            println("[warn] $it")
        }
        if (diagnostics.hasErrors) {
            throw CompileException(Stage.ANALYZE, diagnostics.items.joinToString("; ") { it.message })
        }
        return info
    }

    /** 最近一次 emit() 产出的 @gpu.kernel 设备模块（独立 MLIR，可为空串）。 */
    var lastGpuModule: String = ""
        private set

    fun emit(module: Module, info: SemanticInfo, entry: String?, boundsCheck: Boolean = true): String = try {
        val emitter = MlirEmitter()
        val mlir = emitter.emit(module, info, entry, boundsCheck)
        lastGpuModule = emitter.gpuModuleText()
        mlir
    } catch (e: MlirEmitException) {
        throw CompileException(Stage.EMIT, e.message ?: "MLIR 生成失败")
    }

    fun verifyLowerRun(
        mlir: String,
        entry: String,
        outDir: String?,
        rt: LumeRt? = null,
        kernelNames: List<String> = emptyList(),
    ): Triple<String, String, Long> {
        val backend = MlirC(mlirLib)
        try {
            val module = try {
                backend.parse(mlir)
            } catch (e: Exception) {
                throw CompileException(Stage.VERIFY, e.message ?: "MLIR 解析失败")
            }
            try {
                if (!backend.verify(module)) {
                    throw CompileException(Stage.VERIFY, "MLIR verifier 拒绝了生成的模块")
                }
                val lowered = try {
                    backend.lower(module)
                } catch (e: Exception) {
                    throw CompileException(Stage.LOWER, e.message ?: "方言降级失败")
                }
                try {
                    if (!backend.verify(lowered)) {
                        throw CompileException(Stage.LOWER, "降级后的 MLIR 未通过验证")
                    }
                    val loweredText = backend.print(lowered)
                    val llvmIr = try {
                        backend.toLlvmIr(lowered)
                    } catch (e: Exception) {
                        throw CompileException(Stage.LLVM_IR, e.message ?: "LLVM IR 翻译失败")
                    }
                    if (outDir != null) {
                        NativeFiles.mkdirs(outDir)
                        NativeFiles.writeText("$outDir/verify.mlir", mlir)
                        NativeFiles.writeText("$outDir/verify.lowered.mlir", loweredText)
                        NativeFiles.writeText("$outDir/verify.ll", llvmIr)
                    }
                    val sharedLibs = listOfNotNull(rt?.libraryPath).filter { it.isNotEmpty() }
                    val value = try {
                        backend.run(
                            lowered, entry,
                            sharedLibs = sharedLibs,
                            kernels = kernelNames,
                            onKernel = rt?.let { runtime -> { name, ptr -> runtime.registerKernel(name, ptr) } },
                        )
                    } catch (e: Exception) {
                        throw CompileException(Stage.EXECUTE, e.message ?: "JIT 执行失败")
                    }
                    return Triple(loweredText, llvmIr, value)
                } finally {
                    backend.destroyModule(lowered)
                }
            } finally {
                backend.destroyModule(module)
            }
        } finally {
            backend.close()
        }
    }

    fun compile(source: String, entry: String?, outDir: String?, rt: LumeRt? = null, boundsCheck: Boolean = true): CompileResult {
        val tokens = lex(source)
        val module = parse(tokens)
        val info = analyze(module)
        val mlir = emit(module, info, entry, boundsCheck)
        val actualEntry = entry ?: info.functions.keys.firstOrNull()
            ?: throw CompileException(Stage.EMIT, "找不到可执行入口")

        val activeGpu = if (rt != null) {
            try {
                rt.start()
                rt.gpuActive()
            } catch (e: Exception) {
                throw CompileException(Stage.RUNTIME, e.message ?: "原生运行时初始化失败")
            }
        } else GpuBackend.NONE

        val kernelNames = info.functions.filter { (_, f) ->
            f.annotations.any { it.name == "gpu.kernel" }
        }.keys.toList()

        val (lowered, llvmIr, value) = verifyLowerRun(mlir, actualEntry, outDir, rt, kernelNames)
        return CompileResult(mlir, info, lowered, llvmIr, value, activeGpu)
    }
}
