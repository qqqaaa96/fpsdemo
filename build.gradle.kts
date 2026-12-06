// Top-level build file where you can add configuration options common to all sub-projects/modules.
// 仓库统一在 settings.gradle.kts 的 dependencyResolutionManagement 中声明，
// 不要在这里用 allprojects { repositories { ... } }，否则 AGP 8.x 会报 FAIL_ON_PROJECT_REPOS。
plugins {
    id("com.android.application") version "8.12.0" apply false
    id("org.jetbrains.kotlin.android") version "2.0.21" apply false
    // Kotlin 2.0 起 Compose 编译器作为独立插件
    id("org.jetbrains.kotlin.plugin.compose") version "2.0.21" apply false
}

