import org.jetbrains.kotlin.gradle.dsl.JvmTarget
import org.gradle.api.tasks.testing.Test

plugins {
    id("org.jetbrains.kotlin.jvm")
    id("org.jetbrains.kotlin.plugin.serialization")
}

java {
    sourceCompatibility = JavaVersion.VERSION_17
    targetCompatibility = JavaVersion.VERSION_17
}

kotlin {
    compilerOptions {
        jvmTarget.set(JvmTarget.JVM_17)
    }
}

tasks.withType<Test>().configureEach {
    val exportConfigs = providers.environmentVariable("YUYBOX_DUMP_KERNEL_CONFIGS").orNull == "1"
    val updateGoldens = providers.environmentVariable("YUYBOX_UPDATE_GOLDEN").orNull == "1"
    val exportLinuxSmoke = !providers.environmentVariable("YUYBOX_LINUX_SMOKE_DIR").orNull.isNullOrBlank()
    inputs.property("strictEngineTests", providers.environmentVariable("YUYBOX_STRICT_ENGINE_TESTS").orElse("0"))
    inputs.property("exportKernelConfigs", exportConfigs)
    inputs.property("updateGoldens", updateGoldens)
    inputs.property("exportLinuxSmoke", exportLinuxSmoke)
    // Exported configurations contain this checkout's absolute working paths. Cached test
    // reports cannot stand in for regenerating them, their working directories or goldens.
    val writesFixtures = exportConfigs || updateGoldens || exportLinuxSmoke
    outputs.upToDateWhen { !writesFixtures }
    outputs.doNotCacheIf("Configuration exports and golden updates must execute in this checkout") { writesFixtures }
}

dependencies {
    implementation(project(":core-model"))
    implementation("org.jetbrains.kotlinx:kotlinx-serialization-json:1.13.0")
    testImplementation("junit:junit:4.13.2")
    // G 线 golden 测试：Clash 订阅导入（SubscriptionParser）→ 三内核配置生成的端到端夹具。
    // 仅测试期依赖，不改变 core-config 的运行时依赖方向（core-config 仍不依赖 core-link）。
    testImplementation(project(":core-link"))
}
