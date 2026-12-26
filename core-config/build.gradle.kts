import org.jetbrains.kotlin.gradle.dsl.JvmTarget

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

dependencies {
    implementation(project(":core-model"))
    implementation("org.jetbrains.kotlinx:kotlinx-serialization-json:1.13.0")
    testImplementation("junit:junit:4.13.2")
    // G 线 golden 测试：Clash 订阅导入（SubscriptionParser）→ 三内核配置生成的端到端夹具。
    // 仅测试期依赖，不改变 core-config 的运行时依赖方向（core-config 仍不依赖 core-link）。
    testImplementation(project(":core-link"))
}
