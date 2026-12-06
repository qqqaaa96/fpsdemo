// Top-level build file where you can add configuration options common to all sub-projects/modules.
// 仓库统一在 settings.gradle.kts 的 dependencyResolutionManagement 中声明，
// 不要在这里用 allprojects { repositories { ... } }，否则 AGP 8.x 会报 FAIL_ON_PROJECT_REPOS。
// AGP 9.4.1 + Kotlin 2.4.20 + Compose Compiler 2.4.20 + Gradle 9.7.1 + JDK 21
// Kotlin 2.0 起 Compose 编译器并入 Kotlin 插件，不再用 composeOptions.kotlinCompilerExtensionVersion
// 注意：AGP 9.0+ 内置 Kotlin 支持，不能再声明 org.jetbrains.kotlin.android
plugins {
    id("com.android.application") version "9.4.1" apply false
    id("org.jetbrains.kotlin.plugin.compose") version "2.4.20" apply false
}

