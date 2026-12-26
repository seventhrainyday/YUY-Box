import org.jetbrains.kotlin.gradle.dsl.JvmTarget

plugins {
    id("com.android.application")
    id("org.jetbrains.kotlin.android")
    id("org.jetbrains.kotlin.plugin.compose")
    id("org.jetbrains.kotlin.plugin.serialization")
    id("com.google.devtools.ksp")
}

val releaseKeystore = System.getenv("YUYBOX_KEYSTORE")?.let { File(it) }?.takeIf { it.isFile }
// 版本号由 tag 注入（CI 设置 YUYBOX_VERSION_NAME，去掉前缀 v）；本地默认 1.0.0。
val injectedVersionName = System.getenv("YUYBOX_VERSION_NAME")?.trim()?.removePrefix("v")?.takeIf { it.isNotBlank() }
// versionCode 由版本号派生：major*10000 + minor*100 + patch（1.0.2 -> 10002），保证 tag 发版单调递增。
fun deriveVersionCode(name: String): Int {
    val parts = name.removePrefix("v").substringBefore('-').substringBefore('+').split('.')
        .mapNotNull { it.trim().toIntOrNull() }
    if (parts.isEmpty()) return 1
    return parts.getOrElse(0) { 0 } * 10_000 + parts.getOrElse(1) { 0 } * 100 + parts.getOrElse(2) { 0 }
}
val effectiveVersionName = injectedVersionName ?: "1.0.0"
// tag 发布构建必须使用正式签名；未配置签名时直接失败，而不是产出 debug 签名的 release 包。
// 仅在真正执行 Release 打包任务时检查：同一 tag 构建里的单测/lint 步骤此时还未解密签名，
// 不能因为它们配置工程就抛错。
val releaseTaskRequested = gradle.startParameter.taskNames.any {
    it.contains("Release", ignoreCase = true) || it.contains("release", ignoreCase = false)
}
if (System.getenv("YUYBOX_REQUIRE_RELEASE_SIGNING") == "true" && releaseKeystore == null && releaseTaskRequested) {
    throw GradleException("Release build requires signing: set YUYBOX_KEYSTORE and YUYBOX_KEYSTORE_PASSWORD / YUYBOX_KEY_ALIAS / YUYBOX_KEY_PASSWORD")
}

android {
    namespace = "com.yuybox.app"
    compileSdk = 37
    compileSdkMinor = 1

    defaultConfig {
        applicationId = "com.yuybox.app"
        minSdk = 26
        targetSdk = 37
        versionCode = deriveVersionCode(effectiveVersionName)
        versionName = effectiveVersionName
        vectorDrawables.useSupportLibrary = true
        buildConfigField("String", "LIBBOX_VERSION", "\"1.14.11\"")
        // 检查更新只查询本项目仓库；仓库地址在发版前由发布负责人确认。
        buildConfigField("String", "UPDATE_REPO", "\"seventhrainyday/YUY-Box\"")
    }

    signingConfigs {
        if (releaseKeystore != null) {
            create("release") {
                storeFile = releaseKeystore
                storePassword = System.getenv("YUYBOX_KEYSTORE_PASSWORD")
                keyAlias = System.getenv("YUYBOX_KEY_ALIAS")
                keyPassword = System.getenv("YUYBOX_KEY_PASSWORD")
            }
        }
    }

    buildTypes {
        debug {
            applicationIdSuffix = ".debug"
            versionNameSuffix = "-debug"
            isMinifyEnabled = false
        }
        release {
            isMinifyEnabled = true
            isShrinkResources = true
            proguardFiles(
                getDefaultProguardFile("proguard-android-optimize.txt"),
                "proguard-rules.pro",
            )
            signingConfig = if (releaseKeystore != null) {
                signingConfigs.getByName("release")
            } else {
                signingConfigs.getByName("debug")
            }
            vcsInfo.include = false
        }
    }

    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }

    buildFeatures {
        compose = true
        buildConfig = true
    }

    packaging {
        jniLibs {
            useLegacyPackaging = true
        }
        resources {
            excludes += setOf(
                "/META-INF/{AL2.0,LGPL2.1}",
                "META-INF/DEPENDENCIES",
                "META-INF/LICENSE*",
                "META-INF/NOTICE*",
            )
        }
    }

    splits {
        abi {
            isEnable = true
            reset()
            // 目前接入 arm64 libbox AAR；构建全 ABI 内核后改为含 armeabi-v7a / x86_64。
            include("arm64-v8a", "armeabi-v7a", "x86_64")
            isUniversalApk = false
        }
    }

    lint {
        abortOnError = true
        checkReleaseBuilds = true
        warningsAsErrors = false
    }
}

ksp {
    arg("room.schemaLocation", "$projectDir/schemas")
    arg("room.incremental", "true")
}

kotlin {
    compilerOptions {
        jvmTarget.set(JvmTarget.JVM_17)
    }
}

dependencies {
    implementation(project(":core-model"))
    implementation(project(":core-link"))
    implementation(project(":core-config"))
    implementation(project(":core-backup"))

    // sing-box 1.14.11 官方 libcore（gomobile AAR），见 app/libs/README.md 与 scripts/build-libbox.sh
    implementation(files("libs/libbox.aar"))

    implementation("androidx.core:core-ktx:1.19.1")
    implementation("androidx.activity:activity-compose:1.13.1")
    implementation("androidx.lifecycle:lifecycle-runtime-compose:2.11.1")
    implementation("androidx.lifecycle:lifecycle-viewmodel-compose:2.11.1")
    implementation("androidx.lifecycle:lifecycle-process:2.11.1")
    implementation("androidx.lifecycle:lifecycle-service:2.11.1")

    val composeBom = platform("androidx.compose:compose-bom:2026.12.00")
    implementation(composeBom)
    implementation("androidx.compose.ui:ui")
    implementation("androidx.compose.ui:ui-graphics")
    implementation("androidx.compose.material3:material3")
    implementation("androidx.compose.foundation:foundation")
    debugImplementation("androidx.compose.ui:ui-tooling-preview")
    debugImplementation("androidx.compose.ui:ui-tooling")
    debugImplementation("androidx.compose.ui:ui-test-manifest")

    implementation("androidx.room:room-runtime:2.8.5")
    implementation("androidx.room:room-ktx:2.8.5")
    ksp("androidx.room:room-compiler:2.8.5")
    implementation("androidx.datastore:datastore-preferences:1.3.0")
    implementation("androidx.work:work-runtime-ktx:2.12.0")
    implementation("com.squareup.okhttp3:okhttp:4.12.0")
    implementation("org.jetbrains.kotlinx:kotlinx-coroutines-android:1.11.0")
    implementation("org.jetbrains.kotlinx:kotlinx-serialization-json:1.13.0")

    implementation("com.google.zxing:core:3.5.4")
    implementation("com.journeyapps:zxing-android-embedded:4.3.0") {
        exclude(group = "com.google.zxing", module = "core")
    }

    testImplementation("junit:junit:4.13.2")
    testImplementation("org.jetbrains.kotlinx:kotlinx-coroutines-test:1.11.0")
    androidTestImplementation(composeBom)
    androidTestImplementation("androidx.compose.ui:ui-test-junit4")
    androidTestImplementation("androidx.test.ext:junit:1.3.0")
}
