import org.jetbrains.kotlin.gradle.dsl.JvmTarget

plugins {
    id("com.android.application")
    id("org.jetbrains.kotlin.android")
    id("org.jetbrains.kotlin.plugin.compose")
    id("org.jetbrains.kotlin.plugin.serialization")
    id("com.google.devtools.ksp")
}

val releaseKeystore = System.getenv("YUYBOX_KEYSTORE")?.let { File(it) }?.takeIf { it.isFile }
// The source base version stays independent of the tag; CI checks both after packaging.
val injectedVersionName = System.getenv("YUYBOX_VERSION_NAME")?.trim()?.removePrefix("v")?.takeIf { it.isNotBlank() }
val baseVersionName = injectedVersionName ?: "1.0.18"
require(Regex("(0|[1-9][0-9]*)\\.(0|[1-9][0-9]*)\\.(0|[1-9][0-9]*)").matches(baseVersionName)) {
    "YUYBOX_VERSION_NAME must be a clean MAJOR.MINOR.PATCH base version"
}
val buildNumberText = System.getenv("YUYBOX_BUILD_NUMBER") ?: System.getenv("GITHUB_RUN_NUMBER")
val buildNumber = buildNumberText?.let {
    requireNotNull(it.toLongOrNull()?.takeIf { number -> number > 0 }) { "Invalid build number" }
}
val buildAttemptText = System.getenv("YUYBOX_BUILD_ATTEMPT") ?: System.getenv("GITHUB_RUN_ATTEMPT") ?: "1"
val buildAttempt = requireNotNull(buildAttemptText.toIntOrNull()?.takeIf { it in 1..99 }) {
    "Build attempt must be in 1..99"
}
require(System.getenv("GITHUB_ACTIONS") != "true" || buildNumber != null) { "CI requires a build number" }
// Workflow-wide sequence, shared by test and stable APKs: a later tag must not reset the code.
// Local debug builds use code 1; distributing a signed APK requires the shared sequence.
val effectiveVersionCode = buildNumber?.let {
    require(it <= (2_100_000_000L - 100_000L - buildAttempt) / 100L) { "Android versionCode exhausted" }
    (100_000L + it * 100L + buildAttempt).toInt()
} ?: 1
val buildChannel = System.getenv("YUYBOX_BUILD_CHANNEL") ?: if (
    System.getenv("GITHUB_REF")?.startsWith("refs/tags/v") == true
) "stable" else "test"
require(buildChannel in setOf("test", "stable")) { "Build channel must be test or stable" }
// Make successive maintenance APKs distinguishable, including local modified builds.
val sourceRevision = providers.exec {
    workingDir(rootDir)
    commandLine("git", "rev-parse", "--verify", "HEAD")
    isIgnoreExitValue = true
}.standardOutput.asText.get().trim().let { revision ->
    revision.takeIf { it.length == 40 && it.all { c -> c in '0'..'9' || c in 'a'..'f' } } ?: "unknown"
}
val sourceDirty = sourceRevision == "unknown" || providers.exec {
    workingDir(rootDir)
    commandLine("git", "status", "--porcelain", "--untracked-files=no")
    isIgnoreExitValue = true
}.standardOutput.asText.get().isNotBlank()
val buildMarker = buildNumber?.let { "b$it.$buildAttempt" } ?: "local"
val effectiveVersionName = if (buildChannel == "stable") baseVersionName else {
    "$baseVersionName+${sourceRevision.take(7)}.$buildMarker${if (sourceDirty) ".dirty" else ""}"
}
val generateBuildIdentity by tasks.registering(WriteProperties::class) {
    destinationFile.set(layout.buildDirectory.file("generated/buildIdentity/assets/yuybox-build.properties"))
    property("revision", sourceRevision)
    property("dirty", sourceDirty.toString())
    property("version", effectiveVersionName)
}
tasks.named("preBuild") { dependsOn(generateBuildIdentity) }
val requireBuildNumber by tasks.registering {
    doLast {
        check(buildNumber != null) { "Signed release packaging requires YUYBOX_BUILD_NUMBER (shared CI sequence)" }
    }
}
tasks.configureEach {
    if (name in setOf("packageRelease", "assembleRelease", "packageReleaseBundle", "signReleaseBundle", "bundleRelease")) {
        dependsOn(requireBuildNumber)
    }
}
val releaseSigningReady = releaseKeystore != null && listOf(
    "YUYBOX_KEYSTORE_PASSWORD", "YUYBOX_KEY_ALIAS", "YUYBOX_KEY_PASSWORD",
).all { !System.getenv(it).isNullOrBlank() }

// 在打包任务上拦截，覆盖 build / assemble 等间接调用，不影响 lintRelease 或单测。
if (!releaseSigningReady) {
    val requireReleaseSigning = tasks.register("requireReleaseSigning") {
        doLast {
            throw GradleException("Release packaging requires YUYBOX_KEYSTORE and YUYBOX_KEYSTORE_PASSWORD / YUYBOX_KEY_ALIAS / YUYBOX_KEY_PASSWORD")
        }
    }
    tasks.configureEach {
        if (name in setOf("packageRelease", "assembleRelease", "packageReleaseBundle", "signReleaseBundle", "bundleRelease")) {
            dependsOn(requireReleaseSigning)
        }
    }
}
// 1.0.15 体积实测（arm64 干净构建）：useLegacyPackaging=false（.so 不压缩、extractNativeLibs=false）
// 会因三内核 .so 未压缩（libbox 82MB + libmihomo 40MB + libxray 36MB）使 APK 达 161MB；
// true（压缩 .so，安装时解压）配合 geodata 资源移出 APK 后 APK 约 57MB（仍高于 <45MB 目标）。
// 为避免 2.8 倍体积回退，默认保持压缩打包；可用 -Pyuybox.legacyJniPackaging=false 体验不压缩。
// 要真正达到 <45MB 需重建/裁剪三个内核 AAR（见 README 限制），本版未做，如实记录。
val legacyJniPackaging = providers.gradleProperty("yuybox.legacyJniPackaging")
    .orNull
    ?.toBooleanStrictOrNull()
    ?: true

android {
    namespace = "com.yuybox.app"
    compileSdk = 37
    compileSdkMinor = 1
    sourceSets["androidTest"].assets.srcDir("$projectDir/schemas")
    sourceSets["main"].assets.srcDir(layout.buildDirectory.dir("generated/buildIdentity/assets").get().asFile)

    defaultConfig {
        applicationId = "com.yuybox.app"
        minSdk = 26
        targetSdk = 37
        versionCode = effectiveVersionCode
        versionName = effectiveVersionName
        vectorDrawables.useSupportLibrary = true
        testInstrumentationRunner = "androidx.test.runner.AndroidJUnitRunner"
        buildConfigField("String", "SOURCE_REVISION", "\"$sourceRevision\"")
        buildConfigField("boolean", "SOURCE_DIRTY", sourceDirty.toString())
        // 三内核版本：与 core-model 的 KERNEL_VERSION / MIHOMO_VERSION / XRAY_VERSION 以及
        // scripts/build-*.sh 的钉版变量由 scripts/assert-kernel-versions.sh 在 CI 断言一致。
        buildConfigField("String", "LIBBOX_VERSION", "\"1.14.12\"")
        buildConfigField("String", "MIHOMO_VERSION", "\"1.19.36\"")
        buildConfigField("String", "XRAY_VERSION", "\"26.12.22\"")
        // 检查更新只查询本项目仓库；仓库地址在发版前由发布负责人确认。
        buildConfigField("String", "UPDATE_REPO", "\"seventhrainyday/YUY-Box\"")
    }

    signingConfigs {
        if (releaseSigningReady) {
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
            signingConfig = signingConfigs.findByName("release")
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

    androidResources {
        // 1.0.15：27MB 的 geosite.dat/geoip.dat 不再随 APK 打包，改为按需首启下载 +
        // WorkManager 12h 更新（GeoDataUpdater，SHA256 校验、原子替换、失败保留旧版）。
        // ignoreAssetsPatterns 按目录/文件名匹配（aapt2 规则），"geodata" 会跳过整个目录。
        // 仓库内 src/main/assets/geodata 仍保留给 scripts/fetch-geodata.sh、
        // scripts/validate-kernel-configs.sh 与 JVM 单测使用，只是不进入 APK。
        ignoreAssetsPatterns.add("geodata")
        ignoreAssetsPatterns.add("geodata/*")
    }

    packaging {
        jniLibs {
            // 三个内核 AAR 的 jni/<abi>/*.so 合并后由 ABI splits 按 ABI 过滤进对应分包；
            // 这里不排除任何内核 .so（libbox / libmihomo / libxray 以及它们依赖的 .so 都要保留）。
            useLegacyPackaging = legacyJniPackaging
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
            // 三个内核 AAR 均包含 arm64-v8a / armeabi-v7a / x86 / x86_64；每个 ABI 一个 APK，不做 universal，
            // 也不按需下载内核（内核 so 全部随 APK 打包）。
            include("arm64-v8a", "armeabi-v7a", "x86", "x86_64")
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

    // sing-box 1.14.12 官方 libcore（gomobile AAR），见 app/libs/README.md 与 scripts/build-libbox.sh
    implementation(files("libs/libbox.aar"))
    // Mihomo 1.19.36 / Xray 26.12.22（gomobile AAR），见 app/libs/README.md 与对应 scripts/build-*.sh
    implementation(files("libs/libmihomo.aar"))
    implementation(files("libs/libxray.aar"))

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
    // Baseline Profile 安装器（配合 app/src/main/baseline-prof.txt 与库自带 profile，启动期安装）。
    implementation("androidx.profileinstaller:profileinstaller:1.4.1")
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
    androidTestImplementation("androidx.test:runner:1.6.2")
    androidTestImplementation("androidx.test:core-ktx:1.6.1")
}
