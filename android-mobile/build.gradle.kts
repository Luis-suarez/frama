import java.io.FileInputStream
import java.security.MessageDigest
import java.util.Locale
import java.util.Properties
import org.gradle.api.DefaultTask
import org.gradle.api.file.DirectoryProperty
import org.gradle.api.file.RegularFileProperty
import org.gradle.api.tasks.InputFile
import org.gradle.api.tasks.OutputDirectory
import org.gradle.api.tasks.PathSensitive
import org.gradle.api.tasks.PathSensitivity
import org.gradle.api.tasks.TaskAction
import org.jetbrains.kotlin.gradle.dsl.JvmTarget

plugins {
    alias(libs.plugins.androidApplication)
    alias(libs.plugins.kotlinAndroid)
    alias(libs.plugins.composeCompiler)
}

val keystorePropsFile = rootProject.file("keystore.properties")
val keystoreProps = Properties().apply {
    if (keystorePropsFile.isFile) {
        FileInputStream(keystorePropsFile).use(::load)
    }
}

fun signingProp(propKey: String, envKey: String): String? =
    System.getenv(envKey)?.takeIf { it.isNotBlank() }
        ?: keystoreProps.getProperty(propKey)?.takeIf { it.isNotBlank() }

val releaseStoreFilePath = signingProp("storeFile", "FRAMA_KEYSTORE_PATH")
val releaseStorePassword = signingProp("storePassword", "FRAMA_KEYSTORE_PASSWORD")
val releaseKeyAlias = signingProp("keyAlias", "FRAMA_KEY_ALIAS")
val releaseKeyPassword = signingProp("keyPassword", "FRAMA_KEY_PASSWORD")
val hasReleaseSigning = !releaseStoreFilePath.isNullOrBlank() &&
    !releaseStorePassword.isNullOrBlank() &&
    !releaseKeyAlias.isNullOrBlank() &&
    !releaseKeyPassword.isNullOrBlank()

val allowedAbis = setOf("armeabi-v7a", "arm64-v8a", "x86_64")
val requestedAbis = (project.findProperty("frama.abis") as String?)
    ?.split(",")
    ?.map(String::trim)
    ?.filter(String::isNotEmpty)
    ?.takeIf { it.isNotEmpty() }
    ?: listOf("armeabi-v7a", "arm64-v8a", "x86_64")
require(requestedAbis.all { it in allowedAbis }) {
    "Invalid -Pframa.abis value: $requestedAbis (allowed: $allowedAbis)"
}
val enableSplitAbis = (project.findProperty("frama.splitAbis") as String?)
    ?.equals("true", ignoreCase = true) == true
val requireReleaseSigning = (project.findProperty("frama.requireReleaseSigning") as String?)
    ?.equals("true", ignoreCase = true) == true
val unsignedRelease = (project.findProperty("frama.unsignedRelease") as String?)
    ?.equals("true", ignoreCase = true) == true
require(!(requireReleaseSigning && unsignedRelease)) {
    "Conflicting signing flags: -Pframa.requireReleaseSigning=true cannot be combined with -Pframa.unsignedRelease=true."
}
require(!requireReleaseSigning || hasReleaseSigning) {
    "Release signing is required (-Pframa.requireReleaseSigning=true), but keystore config is incomplete."
}

val sharedNativeJniDir = rootProject.file("android-tv/src/main/jniLibs")

android {
    namespace = "io.github.luissuarez.frama.mobile"
    compileSdk = 35

    buildFeatures {
        compose = true
        buildConfig = true
    }

    defaultConfig {
        applicationId = "io.github.luissuarez.frama"
        minSdk = 28
        targetSdk = 35
        versionCode = 200
        versionName = "0.2.0-rc.1"
        testInstrumentationRunner = "androidx.test.runner.AndroidJUnitRunner"

        if (!enableSplitAbis) {
            ndk {
                abiFilters += requestedAbis
            }
        }
    }

    sourceSets["main"].jniLibs.srcDir(sharedNativeJniDir)

    if (enableSplitAbis) {
        splits {
            abi {
                isEnable = true
                reset()
                include(*requestedAbis.toTypedArray())
                isUniversalApk = true
            }
        }
    }

    signingConfigs {
        if (hasReleaseSigning) {
            create("release") {
                storeFile = rootProject.file(releaseStoreFilePath!!)
                storePassword = releaseStorePassword
                keyAlias = releaseKeyAlias
                keyPassword = releaseKeyPassword
            }
        }
    }

    buildTypes {
        release {
            isMinifyEnabled = true
            isShrinkResources = true
            proguardFiles(
                getDefaultProguardFile("proguard-android-optimize.txt"),
                "proguard-rules.pro",
            )
            signingConfig = when {
                unsignedRelease -> null
                hasReleaseSigning -> signingConfigs.getByName("release")
                else -> signingConfigs.getByName("debug")
            }
        }
    }

    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }

    packaging {
        resources {
            pickFirsts += listOf("/META-INF/AL2.0", "/META-INF/LGPL2.1")
        }
        jniLibs {
            // Strip legacy/unsupported ABIs bundled by JNA/FFmpeg AARs that lack libemby_core.so
            // so the universal APK stays lean and never crashes with UnsatisfiedLinkError.
            excludes += setOf(
                "lib/armeabi/**",
                "lib/mips/**",
                "lib/mips64/**",
                "lib/x86/**",
            )
        }
    }
}

abstract class SyncMobileBundledLicensesTask : DefaultTask() {
    @get:InputFile
    @get:PathSensitive(PathSensitivity.NONE)
    abstract val licenseFile: RegularFileProperty

    @get:InputFile
    @get:PathSensitive(PathSensitivity.NONE)
    abstract val noticesFile: RegularFileProperty

    @get:OutputDirectory
    abstract val outputDir: DirectoryProperty

    @TaskAction
    fun syncLicenses() {
        val targetDir = outputDir.get().asFile.resolve("licenses")
        targetDir.deleteRecursively()
        targetDir.mkdirs()
        licenseFile.get().asFile.copyTo(targetDir.resolve("LICENSE"), overwrite = true)
        noticesFile.get().asFile.copyTo(targetDir.resolve("THIRD_PARTY_NOTICES.md"), overwrite = true)
    }
}

androidComponents {
    onVariants { variant ->
        val capitalizedVariant = variant.name.replaceFirstChar { it.titlecase(Locale.ROOT) }
        val syncTask = tasks.register<SyncMobileBundledLicensesTask>(
            "syncBundledLicensesTo${capitalizedVariant}Assets",
        ) {
            licenseFile.set(rootProject.layout.projectDirectory.file("LICENSE"))
            noticesFile.set(rootProject.layout.projectDirectory.file("THIRD_PARTY_NOTICES.md"))
        }
        variant.sources.assets?.addGeneratedSourceDirectory(
            syncTask,
            SyncMobileBundledLicensesTask::outputDir,
        )
    }
}

kotlin {
    compilerOptions {
        jvmTarget.set(JvmTarget.JVM_17)
    }
}

dependencies {
    implementation(project(":shared-domain"))
    implementation(project(":shared-state"))
    implementation(project(":shared-ui"))

    implementation(libs.androidx.core.ktx)
    implementation(libs.androidx.activity.compose)
    implementation(libs.androidx.lifecycle.runtime.ktx)
    implementation(libs.androidx.browser)
    implementation(libs.kotlinx.coroutines.android)

    implementation(libs.androidx.compose.ui)
    implementation(libs.androidx.compose.foundation)
    implementation(libs.androidx.compose.material3)
    implementation(libs.androidx.compose.material3.window.size)

    implementation(libs.coil.compose)
    implementation(libs.okhttp)
    implementation(libs.media3.exoplayer)
    implementation(libs.media3.session)

    implementation(libs.androidx.camera.core)
    implementation(libs.androidx.camera.camera2)
    implementation(libs.androidx.camera.lifecycle)
    implementation(libs.androidx.camera.view)
    implementation(libs.zxing.core)

    testImplementation(kotlin("test"))
    testImplementation(libs.kotlinx.coroutines.test)

    androidTestImplementation(libs.androidx.test.ext.junit)
    androidTestImplementation(libs.androidx.test.runner)
    androidTestImplementation(libs.androidx.test.uiautomator)
    androidTestImplementation(libs.androidx.compose.ui.test.junit4)
    debugImplementation(libs.androidx.compose.ui.test.manifest)
}

val verifyRequiredNativeLibs = tasks.register("verifyRequiredNativeLibs") {
    val jniDir = sharedNativeJniDir
    val abis = requestedAbis
    doLast {
        val missing = abis.filter { abi ->
            !jniDir.resolve("$abi/libemby_core.so").isFile
        }
        if (missing.isNotEmpty()) {
            throw GradleException(
                "Missing libemby_core.so for ABI(s): $missing under ${jniDir.absolutePath}. " +
                    "Run ./core/scripts/build-android.sh --abi ${abis.joinToString(",")} first.",
            )
        }
    }
}

tasks.matching { it.name.startsWith("merge") && it.name.endsWith("JniLibFolders") }.configureEach {
    dependsOn(verifyRequiredNativeLibs)
}

tasks.register("generateReleaseSha256Sums") {
    group = "verification"
    description = "Generate SHA256SUMS.txt for all assembled release APKs under build/outputs/apk/release"
    dependsOn("assembleRelease")
    val releaseDirProvider = layout.buildDirectory.dir("outputs/apk/release")
    outputs.file(releaseDirProvider.map { it.file("SHA256SUMS.txt") })
    doLast {
        val releaseDir = releaseDirProvider.get().asFile
        val apks = releaseDir.listFiles { f -> f.isFile && f.extension.equals("apk", ignoreCase = true) }
            ?.sortedBy { it.name }
            .orEmpty()
        if (apks.isEmpty()) {
            throw GradleException("No release APKs found in ${releaseDir.absolutePath}")
        }
        val lines = apks.map { apk ->
            val digest = MessageDigest.getInstance("SHA-256")
            apk.inputStream().use { input ->
                val buf = ByteArray(64 * 1024)
                while (true) {
                    val read = input.read(buf)
                    if (read <= 0) break
                    digest.update(buf, 0, read)
                }
            }
            val hex = digest.digest().joinToString("") { "%02x".format(Locale.US, it) }
            "$hex  ${apk.name}"
        }
        val sumsFile = releaseDir.resolve("SHA256SUMS.txt")
        sumsFile.writeText(lines.joinToString("\n") + "\n", Charsets.UTF_8)
        logger.lifecycle("Generated ${sumsFile.absolutePath} (${apks.size} APK entries)")
    }
}
