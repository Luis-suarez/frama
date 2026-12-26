import java.io.File
import org.jetbrains.kotlin.gradle.dsl.JvmTarget

plugins {
    alias(libs.plugins.kotlinMultiplatform)
    alias(libs.plugins.androidLibrary)
    alias(libs.plugins.composeMultiplatform)
    alias(libs.plugins.composeCompiler)
}

kotlin {
    // V1.0 starts with Android TV only; Android mobile & Windows desktop targets plug in cleanly later.
    androidTarget {
        compilerOptions {
            jvmTarget.set(JvmTarget.JVM_17)
        }
    }

    sourceSets {
        commonMain.dependencies {
            api(project(":shared-domain"))
            api(project(":shared-state"))
            implementation(compose.runtime)
            implementation(compose.foundation)
            implementation(compose.material3)
            implementation(compose.ui)
            implementation(libs.kotlinx.coroutines.core)
            implementation(libs.coil.compose)
        }

        commonTest.dependencies {
            implementation(kotlin("test"))
            implementation(libs.kotlinx.coroutines.test)
        }

        androidMain.dependencies {
            implementation(libs.androidx.core.ktx)
            implementation(libs.kotlinx.coroutines.android)
            // Official UniFFI Kotlin bindings depend on JNA AAR (strictly isolated to androidMain).
            implementation("net.java.dev.jna:jna:${libs.versions.jna.get()}@aar")
            // Media3 + HLS + Jellyfin FFmpeg audio decoder & Coil OkHttp backend strictly isolated to androidMain.
            implementation(libs.media3.exoplayer)
            implementation(libs.media3.exoplayer.hls)
            implementation(libs.media3.datasource.okhttp)
            implementation(libs.media3.session)
            implementation(libs.media3.ui)
            implementation(libs.media3.ffmpeg.decoder)
            implementation(libs.ass.media.get().toString()) {
                // Keep Kotlin stdlib aligned with project Kotlin plugin (2.1.20).
                exclude(group = "org.jetbrains.kotlin", module = "kotlin-stdlib")
            }
            implementation(libs.coil.network.okhttp)
            implementation(libs.okhttp)
        }

        val androidUnitTest by getting {
            dependencies {
                // Desktop JNA JAR for host JVM L2 runtime contract tests against libemby_core.{so,dylib}
                // (test-only classpath; never packaged into Android APKs).
                implementation("net.java.dev.jna:jna:${libs.versions.jna.get()}")
            }
        }
    }
}

android {
    namespace = "io.github.luissuarez.frama.shared"
    compileSdk = 35

    defaultConfig {
        minSdk = 28
        consumerProguardFiles("consumer-rules.pro")
    }

    testOptions {
        unitTests.all { test ->
            val hostRustLibDirFile = rootProject.file("core/target/debug")
            val hostRustLibDir = hostRustLibDirFile.absolutePath
            val existingJnaPath = System.getProperty("jna.library.path")
            val combinedJnaPath = if (existingJnaPath.isNullOrBlank()) {
                hostRustLibDir
            } else {
                "$hostRustLibDir${File.pathSeparator}$existingJnaPath"
            }
            test.systemProperty("jna.library.path", combinedJnaPath)
            test.systemProperty("frama.nativeLibDir", hostRustLibDir)

            // Track host native library bytes as explicit Gradle task inputs so Rust-only changes
            // invalidate UP-TO-DATE / build cache for JNA runtime contract tests (P2-04).
            val hostNativeLibs = listOf("libemby_core.dylib", "libemby_core.so", "emby_core.dll")
                .map { File(hostRustLibDirFile, it) }
                .filter { it.isFile }
            if (hostNativeLibs.isNotEmpty()) {
                test.inputs.files(hostNativeLibs)
                    .withPropertyName("framaHostNativeLibs")
                    .withPathSensitivity(org.gradle.api.tasks.PathSensitivity.NAME_ONLY)
            }

            val requireNativeJna = System.getProperty("frama.requireNativeJnaTest")
            requireNativeJna?.let {
                test.systemProperty("frama.requireNativeJnaTest", it)
            }
            if (requireNativeJna.equals("true", ignoreCase = true)) {
                // Strictly disable build-cache / UP-TO-DATE skipping when strict JNA verification is requested.
                test.outputs.upToDateWhen { false }
                test.outputs.cacheIf { false }
            }
        }
    }

    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }
}

val verifyGeneratedUniFFIBindings = tasks.register("verifyGeneratedUniFFIBindings") {
    val bindingFile = project.file("src/androidMain/kotlin/uniffi/emby_core/emby_core.kt")
    doLast {
        if (!bindingFile.isFile) {
            throw GradleException(
                "Missing generated UniFFI Kotlin bindings at ${bindingFile.absolutePath}. " +
                    "Run ./core/scripts/build-android.sh (e.g. --debug --abi arm64-v8a) before building Android targets.",
            )
        }
    }
}

tasks.matching { it.name.startsWith("compile") && it.name.endsWith("KotlinAndroid") }.configureEach {
    dependsOn(verifyGeneratedUniFFIBindings)
}
