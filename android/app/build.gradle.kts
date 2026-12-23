/*
 *    Copyright 2022-2024 mkckr0 <https://github.com/mkckr0>
 *
 *    Licensed under the Apache License, Version 2.0 (the "License");
 *    you may not use this file except in compliance with the License.
 *    You may obtain a copy of the License at
 *
 *        http://www.apache.org/licenses/LICENSE-2.0
 *
 *    Unless required by applicable law or agreed to in writing, software
 *    distributed under the License is distributed on an "AS IS" BASIS,
 *    WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
 *    See the License for the specific language governing permissions and
 *    limitations under the License.
 */

@file:Suppress("UnstableApiUsage")

import java.util.Properties
import com.google.protobuf.gradle.proto

plugins {
    alias(libs.plugins.android.application)
    alias(libs.plugins.kotlin.android)
    alias(libs.plugins.kotlin.compose)
    alias(libs.plugins.kotlin.plugin.serialization)
    alias(libs.plugins.protobuf)
}

android {
    namespace = "io.github.mkckr0.audio_share_app"
    compileSdk = 35

    defaultConfig {
        applicationId = "io.github.mkckr0.audio_share_app"
        // Shizuku's api aar declares minSdk 24; injection itself needs Android 12 (see InjectRuntime).
        minSdk = 24
        targetSdk = 35
        versionCode = 3019
        versionName = "0.3.0"
        base.archivesName = "${rootProject.name}-$versionName"
        testInstrumentationRunner = "androidx.test.runner.AndroidJUnitRunner"
    }

    signingConfigs {
        create("release") {
            // Optional: create android/keystore.properties (storeFile, storePassword,
            // keyAlias, keyPassword) to sign release builds. Without it, debug builds
            // work out of the box and release produces an unsigned APK.
            val ksFile = rootProject.file("keystore.properties")
            if (ksFile.exists()) {
                val keystoreProperties = Properties().apply {
                    load(ksFile.inputStream())
                }
                storeFile = file(keystoreProperties.getProperty("storeFile"))
                keyAlias = keystoreProperties.getProperty("keyAlias")
                storePassword = keystoreProperties.getProperty("storePassword")
                keyPassword = keystoreProperties.getProperty("keyPassword")
                enableV3Signing = true
            }
        }
    }

    buildTypes {
        release {
            isMinifyEnabled = true
            isShrinkResources = true
            isDebuggable = false
            isProfileable = false
            proguardFiles(getDefaultProguardFile("proguard-android-optimize.txt"), "proguard-rules.pro")
            if (rootProject.file("keystore.properties").exists()) {
                signingConfig = signingConfigs["release"]
            }
        }
    }

    // One APK per phone ABI; dist ships them renamed to AudioDrop-android-arm64.apk / AudioDrop-android-arm32.apk
    // (armeabi-v7a). x86/x86_64 are emulator-only and not shipped — add them to this list and
    // rebuild locally when an emulator build is needed. versionCode stays the single monotonic
    // series shared by every ABI.
    splits {
        abi {
            isEnable = true
            reset()
            include("armeabi-v7a", "arm64-v8a")
            isUniversalApk = false
        }
    }

    kotlin {
        jvmToolchain(17)
        // Kadb is published with Kotlin 2.2 metadata; this toolchain is 2.0. Its public API is
        // plain classes and suspend functions, so reading it is safe.
        compilerOptions {
            freeCompilerArgs.add("-Xskip-metadata-version-check")
        }
    }

    buildFeatures {
        compose = true
        buildConfig = true
    }

    // DirectClient only calls android.util.Log, whose default android.jar stub throws in local
    // JVM tests; returning default values lets DirectClientLoopbackTest run the real sockets.
    testOptions {
        unitTests {
            isReturnDefaultValues = true
        }
    }

    sourceSets {
        getByName("main") {
            proto {
                srcDir("../../protos")
            }
        }
    }

    dependenciesInfo {
        includeInApk = false
        includeInBundle = false
    }

    androidResources {
        generateLocaleConfig = true
    }

    packaging {
        resources {
            // BouncyCastle and jspecify ship multi-release OSGI manifests with the same path;
            // nothing reads them at runtime.
            excludes += listOf(
                "META-INF/versions/9/OSGI-INF/MANIFEST.MF",
                "META-INF/versions/9/module-info.class",
            )
        }
    }
}

dependencies {

    implementation(libs.androidx.core.ktx)
    implementation(libs.androidx.lifecycle.runtime.ktx)
    implementation(libs.androidx.activity.compose)
    implementation(platform(libs.androidx.compose.bom))
    implementation(libs.androidx.ui)
    implementation(libs.androidx.ui.graphics)
    implementation(libs.androidx.ui.tooling.preview)
    implementation(libs.androidx.material3)
    implementation(libs.androidx.navigation.compose)
    implementation(libs.androidx.material.icons.extended)
    implementation(libs.androidx.media3.session)
    implementation(libs.androidx.datastore.preferences)
    implementation(libs.ktor.network)
    implementation(libs.google.protobuf.kotlin.lite)
    implementation(libs.kotlinx.coroutines.guava)
    // Self-service wireless ADB: pairing (SPAKE2 + TLS 1.3) and a shell, all inside the app,
    // so injection no longer needs a PC. Conscrypt supplies the TLS 1.3 PSK socket.
    implementation(libs.kadb.android)
    // Already present at runtime as kadb-android's transitive dependency; declared explicitly so
    // Injector can call HiddenApiBypass (lifts non-SDK restrictions for audio-policy injection on
    // stock Android 12-16 phones, where the legacy VMRuntime reflection is itself blocked).
    // Pure Java (Apache-2.0), no native code; kept intact by proguard-rules.pro.
    implementation(libs.hiddenapibypass)
    implementation(libs.conscrypt.android)
    // Shizuku route: official Rikka lib. `Shizuku.newProcess` runs a command as shell, which is the
    // same thing `am instrument` needs — no wireless debugging, no root.
    implementation(libs.shizuku.api)
    implementation(libs.shizuku.provider)

    testImplementation(libs.junit)
    testImplementation(platform(libs.androidx.compose.bom))

    androidTestImplementation(libs.androidx.junit)
    androidTestImplementation(libs.androidx.espresso.core)
    androidTestImplementation(platform(libs.androidx.compose.bom))
    androidTestImplementation(libs.androidx.ui.test.junit4)

    debugImplementation(libs.androidx.ui.tooling)
    debugImplementation(libs.androidx.ui.test.manifest)
}

protobuf {
    protoc {
        artifact = "com.google.protobuf:protoc:${libs.versions.protobuf.get()}"
    }
    generateProtoTasks {
        all().forEach { task ->
            task.builtins {
                create("java")  {
                    option("lite")
                }
            }
        }
    }
}