import org.jetbrains.intellij.platform.gradle.TestFrameworkType

plugins {
    id("org.jetbrains.kotlin.jvm")
    id("org.jetbrains.intellij.platform")
}

val baselineClion = "2026.2.2"
val clionHome = providers.gradleProperty("clion.home").orElse(providers.environmentVariable("CLION_HOME"))
val clionVerifierHome = providers.gradleProperty("clion.verify.home").orElse(clionHome)

dependencies {
    testImplementation(libs.junit)

    intellijPlatform {
        // Build releases against the oldest supported SDK. Use clion.home for local IDE tests.
        val localHome = clionHome.orNull?.takeIf(String::isNotBlank)
        if (localHome == null) clion(baselineClion) else local(localHome)
        bundledModule("intellij.platform.debugger")
        bundledPlugin("com.intellij.mcpServer")
        testFramework(TestFrameworkType.Platform)
    }
}

// 兼容范围显式固定（CLion 2026.2+，不设上限；sinceBuild 262 与 README 徽章一致）
intellijPlatform {
    // 嵌入式调试工具没有设置项搜索索引需求，跳过该耗时的构建步骤
    buildSearchableOptions = false
    pluginConfiguration {
        ideaVersion {
            sinceBuild = "262"
            untilBuild = provider { null }
        }
    }
    pluginVerification {
        ides {
            create("CL", baselineClion)
            clionVerifierHome.orNull?.takeIf(String::isNotBlank)?.let { local(it) }
        }
    }
}

