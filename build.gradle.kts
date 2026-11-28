plugins {
    kotlin("multiplatform") version "2.4.21"
}

repositories {
    mavenCentral()
}

kotlin {
    jvm()

    tasks.register<JavaExec>("lume") {
        group = "application"
        description = "Run the LumeC JVM frontend CLI"
        classpath = kotlin.targets["jvm"]!!.compilations["main"]!!.runtimeDependencyFiles!!
        mainClass.set("lume.frontend.LumeCliKt")
    }

    sourceSets {
        val commonMain by getting
        val commonTest by getting {
            dependencies {
                implementation(kotlin("test"))
            }
        }
    }
}
