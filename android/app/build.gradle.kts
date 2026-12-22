/*
 * This Source Code Form is subject to the terms of the Mozilla Public
 * License, v. 2.0. If a copy of the MPL was not distributed with this
 * file, You can obtain one at https://mozilla.org/MPL/2.0/.
 *
 * Parts of this file are derived from SDL 2's Android project template, which
 * has a different license. Please see vendor/SDL/LICENSE.txt for details.
 */
import org.gradle.nativeplatform.platform.internal.DefaultNativePlatform
import java.io.File

plugins {
    id("com.android.application") version("8.10.1")
    id("com.github.willir.rust.cargo-ndk-android") version("0.3.4")
    id("org.jetbrains.kotlin.android") version("2.0.21")
}

fun runTouchHLEVersionTool(wantBranding: Boolean): String {
    val output = providers.exec {
        commandLine("cargo", "run", "--package", "touchHLE_version")
        if (wantBranding) {
            args("--", "--branding")
        }
    }.standardOutput.asText.get().trim()

    return output
}

fun getTouchHLEBranding(): String {
    return runTouchHLEVersionTool(/* wantBranding: */ true)
}

fun getTouchHLEVersionName(): String {
    return runTouchHLEVersionTool(/* wantBranding: */ false)
}

fun join(prefix: String, separator: String, branding: String): String {
    return if (branding.isEmpty()) prefix else prefix + separator + branding
}

android {
    ndkVersion = "25.2.9519653"
    compileSdk = 34
    buildFeatures {
        buildConfig = true
    }
    defaultConfig {
        val branding = getTouchHLEBranding()
        applicationId = "org.touchhle.android"
        if (!branding.isEmpty()) {
            applicationIdSuffix = branding.lowercase()
        }
        resValue("string", "app_name", join("touchHLE", " ", branding))
        buildConfigField("String", "APP_NAME", "\"${join("touchHLE", " ", branding)}\"")
        manifestPlaceholders["icon"] = join("@drawable/icon", "_", branding.lowercase())
        buildConfigField("int", "APP_ICON", join("R.drawable.icon", "_", branding.lowercase()))
        versionName = join(getTouchHLEVersionName(), " ", branding)

        minSdk = 21 // first version with AArch64
        targetSdk = 31
        externalNativeBuild {
            ndkBuild {
                arguments("APP_PLATFORM=android-21")
                // abiFilters 'armeabi-v7a', 'arm64-v8a', 'x86', 'x86_64'
                // Only 'arm64-v8a' and 'x86_64' are supported by dynarmic
                // and hence touchHLE. The 'x86_64' build works, but the main
                // use for that would be the emulator in Android Studio, and
                // its OpenGL ES implementations don't seem to work properly
                // with touchHLE, so we disable it to reduce build time and
                // avoid shipping stuff we haven't meaningfully tested.
                // Make sure this matches the cargoNdk targets below.
                abiFilters("arm64-v8a")
            }
        }
    }
    // The target JVM version must be the same for Java and Kotlin.
    compileOptions {
        sourceCompatibility(JavaVersion.VERSION_11)
        targetCompatibility(JavaVersion.VERSION_11)
    }
    kotlinOptions {
        jvmTarget = "11"
    }
    buildTypes {
        release {
            signingConfig = signingConfigs.getByName("debug")
            isMinifyEnabled = false
            isDebuggable = true // allow use of ADB to manage files, etc
        }
        debug {
            isMinifyEnabled = false
            packaging {
                jniLibs.keepDebugSymbols.add("**/*.so")
            }
            isDebuggable = true
            isJniDebuggable = true
        }
    }

    applicationVariants.all {
        val variantName = name.replaceFirstChar { char ->
            if (char.isLowerCase()) char.titlecase() else char.toString()
        }
        tasks.named("merge${variantName}Assets").configure {
            dependsOn("externalNativeBuild${variantName}")
        }
    }

    sourceSets {
        getByName("main") {
            java.srcDir("${rootDir.parentFile}/vendor/SDL/android-project/app/src/main/java")
            assets.srcDir(File(project.layout.buildDirectory.get().asFile, "generated/licenseAssets"))
        }
    }

    if (!project.hasProperty("EXCLUDE_NATIVE_LIBS")) {
        sourceSets {
            getByName("main") {
                jniLibs.srcDir("${projectDir}/jniLibs")
            }
        }
        externalNativeBuild {
            ndkBuild {
                path("jni/Android.mk")
            }
        }
    }

    lint {
        abortOnError = false
        checkReleaseBuilds = false
    }
    namespace = "org.touchhle.android"
}

cargoNdk {
    // Make sure this matches the android abiFilters above.
    targets = arrayListOf("arm64")
    module = ".."
    librariesNames = arrayListOf("libtouchHLE.so", "libSDL2.so", "libc++_shared.so")
    extraCargoEnv = mapOf(
        "ANDROID_NDK" to android.ndkDirectory.toString(),
        "ANDROID_NDK_HOME" to android.ndkDirectory.toString(),
    )

    if (DefaultNativePlatform.host().operatingSystem.isWindows) {
        val binPath =
            android.ndkDirectory.toPath().resolve("toolchains/llvm/prebuilt/windows-x86_64/bin")
        val clangPath = binPath.resolve("clang.exe")
        val clangXXPath = binPath.resolve("clang++.exe")

        if (!clangPath.toFile().exists()) {
            throw GradleException("NDK clang compiler not found at expected location: $clangPath")
        }
        if (!clangXXPath.toFile().exists()) {
            throw GradleException("NDK clang++ compiler not found at expected location: $clangXXPath")
        }

        extraCargoEnv.putAll(
            mapOf(
                "CC" to clangPath.toString(),
                "CXX" to clangXXPath.toString(),
                // The default generator on Windows (Visual Studio) does not respect
                // the CC and CXX environment variables. Using Ninja ensures that
                // the specified compilers are used
                "CMAKE_GENERATOR" to "Ninja",
            )
        )
    }
    // The default feature, "static", makes us use static linking for SDL2 and OpenAL Soft.
    // For Android, we need dynamic linking for SDL2, but static linking for OpenAL Soft.
    extraCargoBuildArguments = arrayListOf(
        "--lib",
        "--no-default-features",
        "--features",
        "touchHLE_openal_soft_wrapper/static,sdl2/bundled"
    )
}

dependencies {
    implementation(fileTree("libs") {
        include("*.jar")
    })
    implementation("com.google.android.material:material:1.12.0")
    implementation("androidx.appcompat:appcompat:1.7.0")
    implementation("androidx.recyclerview:recyclerview:1.3.2")
}

// Copies the license texts produced by Cargo's build.rs (plus PVRTDecompress's
// license) into generated APK assets so the Material launcher's Copyright info
// viewer can show the exact same text as licenses::get_text() without SDL.
val generatedLicenseAssetsDir = layout.buildDirectory.dir("generated/licenseAssets")
val prepareLicenseAssets = tasks.register("prepareLicenseAssets") {
    dependsOn("buildCargoNdkRelease")
    doLast {
        val outRoot: File = generatedLicenseAssetsDir.get().asFile.resolve("licenses")
        outRoot.mkdirs()
        val repoRoot: File = project.rootDir.parentFile
        // Root build.rs writes rust_dependencies.txt and dynarmic_license.txt into
        // OUT_DIR. Newer Cargo uses build/touchHLE/<hash>/out; older Cargo uses
        // build/touchhle-<hash>/out. Both work with this shallow directory walk.
        val buildRoots = listOf(
            "target/aarch64-linux-android/release/build",
            "target/release/build",
            "target/debug/build"
        )
        var frontier = ArrayList<File>()
        for (rel in buildRoots) {
            val d = File(repoRoot, rel)
            if (d.isDirectory) frontier.add(d)
        }
        val foundOut = ArrayList<File>()
        for (level in 0 until 5) {
            val next = ArrayList<File>()
            for (cur in frontier) {
                val outDir = if (cur.name == "out") cur else File(cur, "out")
                if (File(outDir, "rust_dependencies.txt").isFile && File(outDir, "dynarmic_license.txt").isFile) {
                    foundOut.add(outDir)
                }
                if (cur.name != "out") {
                    val kids = cur.listFiles()
                    if (kids != null) {
                        for (k in kids) {
                            if (k.isDirectory) next.add(k)
                        }
                    }
                }
            }
            frontier = next
        }

        var rustDeps = ""
        var dynarmicLic: String? = null
        if (foundOut.isNotEmpty()) {
            foundOut.sortByDescending { it.lastModified() }
            val chosen = foundOut[0]
            logger.lifecycle("Using Cargo license OUT_DIR: " + chosen.absolutePath)
            rustDeps = File(chosen, "rust_dependencies.txt").readText(Charsets.UTF_8)
            dynarmicLic = File(chosen, "dynarmic_license.txt").readText(Charsets.UTF_8)
        } else {
            logger.warn("Cargo OUT_DIR license files not found in target build dir; using README fallback for Dynarmic.")
        }

        if (dynarmicLic == null) {
            val readmeFile = File(repoRoot, "vendor/dynarmic/README.md")
            val licFile = File(repoRoot, "vendor/dynarmic/LICENSE.txt")
            if (readmeFile.isFile && licFile.isFile) {
                val readme = readmeFile.readText(Charsets.UTF_8).replace("\r\n", "\n")
                val marker = "\nLegal\n-----\n"
                val idx = readme.indexOf(marker)
                val legalPart = if (idx >= 0) readme.substring(idx + marker.length) else readme
                val clean = legalPart.replace("\n```\n", "\n")
                val lic = licFile.readText(Charsets.UTF_8)
                dynarmicLic = clean.replace(
                    "dynarmic is under a 0BSD license. See LICENSE.txt for more details.",
                    lic
                )
            }
        }
        File(outRoot, "rust_dependencies.txt").writeText(rustDeps, Charsets.UTF_8)
        File(outRoot, "dynarmic_license.txt").writeText(dynarmicLic ?: "", Charsets.UTF_8)
        File(repoRoot, "vendor/PVRTDecompress/LICENSE.md")
            .copyTo(File(outRoot, "pvrtd_license.txt"), overwrite = true)
    }
}
tasks.matching { it.name == "mergeReleaseAssets" || it.name == "packageRelease" }.configureEach {
    dependsOn(prepareLicenseAssets)
}
tasks.withType(org.gradle.api.tasks.compile.JavaCompile::class.java).configureEach {
    options.encoding = "UTF-8"
}
