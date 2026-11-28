import org.jetbrains.kotlin.gradle.plugin.mpp.KotlinNativeTarget

plugins {
    kotlin("multiplatform") version "2.4.21"
}

repositories {
    mavenCentral()
}

val nativeLibDir = (System.getenv("LUME_NATIVE_LIB_DIR")?.takeIf { it.isNotBlank() }
    ?: layout.buildDirectory.dir("native").get().asFile.absolutePath)
    .let(::file)

fun KotlinNativeTarget.configureLumeInterop() {
    compilations.getByName("main").cinterops {
        create("lumeRt") {
            defFile(project.file("native/cinterop/lume_rt.def"))
            includeDirs(project.file("native/cinterop"))
            compilerOpts("-I${project.file("ffi/headers").absolutePath}")
            // libffi 只参与链接；runtime 自身已是静态归档。CI 可把 libffi.a 放在同一目录。
            linkerOpts("-L${nativeLibDir.absolutePath}", "-llume_rt", "-lffi")
        }
        create("mlirCapi") {
            defFile(project.file("native/cinterop/mlir_capi.def"))
            includeDirs(project.file("ffi/headers"))
            compilerOpts("-I${project.file("ffi/headers").absolutePath}")
            linkerOpts("-L${nativeLibDir.absolutePath}", "-llume-mlir-capi")
            if (name.startsWith("linux")) {
                // MLIR JIT 要在进程里解析静态链入的 lume_* 符号。
                linkerOpts("-Wl,-rpath,${nativeLibDir.absolutePath}", "-Wl,--export-dynamic")
            }
            if (name.startsWith("macos")) {
                linkerOpts("-Wl,-rpath,${nativeLibDir.absolutePath}")
            }
        }
    }
    binaries.executable {
        entryPoint = "lume.frontend.main"
    }
}

kotlin {
    jvm()

    linuxX64 { configureLumeInterop() }
    macosX64 { configureLumeInterop() }
    macosArm64 { configureLumeInterop() }
    mingwX64 { configureLumeInterop() }

    sourceSets {
        val commonMain by getting {
            dependencies {
                implementation(kotlin("stdlib"))
            }
        }
        val commonTest by getting {
            dependencies {
                implementation(kotlin("test"))
            }
        }
        val nativeMain by creating {
            dependsOn(commonMain)
        }
        val linuxX64Main by getting { dependsOn(nativeMain) }
        val macosX64Main by getting { dependsOn(nativeMain) }
        val macosArm64Main by getting { dependsOn(nativeMain) }
        val mingwX64Main by getting { dependsOn(nativeMain) }
    }
}

tasks.named<Jar>("jvmJar") {
    manifest {
        attributes["Main-Class"] = "lume.frontend.LumeCliKt"
    }
}

tasks.register<JavaExec>("lume") {
    group = "application"
    description = "Run the LumeC JVM frontend CLI"
    classpath = kotlin.targets["jvm"]!!.compilations["main"]!!.runtimeDependencyFiles!!
    mainClass.set("lume.frontend.LumeCliKt")
}
