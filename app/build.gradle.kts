plugins {
    id("com.android.application")
    // AGP 9.0+ 内置 Kotlin 支持，不能再应用 org.jetbrains.kotlin.android
    id("org.jetbrains.kotlin.plugin.compose")
}

android {
    namespace = "com.framecheck.app"
    compileSdk {
        version =
            release(37) {
                minorApiLevel = 0
            }
    }

    defaultConfig {
        applicationId = "com.framecheck.app"
        // miuix-blur 0.9.4 要求 minSdk >= 33
        minSdk = 33
        targetSdk = 37
        versionCode = 1
        versionName = "1.0"

        testInstrumentationRunner = "androidx.test.runner.AndroidJUnitRunner"
        vectorDrawables {
            useSupportLibrary = true
        }
    }

    buildTypes {
        release {
            isMinifyEnabled = false
            proguardFiles(
                getDefaultProguardFile("proguard-android-optimize.txt"),
                "proguard-rules.pro"
            )
        }
    }
    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_21
        targetCompatibility = JavaVersion.VERSION_21
    }
    // Compose 编译器由 org.jetbrains.kotlin.plugin.compose 提供
    buildFeatures {
        compose = true
    }
    // Kotlin 2.0 起不再需要 kotlinCompilerExtensionVersion，由 plugin.compose 接管
    packaging {
        resources {
            excludes += "/META-INF/{AL2.0,LGPL2.1}"
        }
    }

    // 关键：.tflite 必须不被压缩，否则 assets.openFd() 会报 “probably compressed”
    androidResources {
        noCompress += listOf("tflite", "lite", "bin") // 关键：tflite 不被压缩
    }
}

dependencies {
    implementation("androidx.core:core-ktx:1.13.1")

    // activity-compose 1.13.0+ 才会通过 ComponentActivity 自动提供
    // LocalNavigationEventDispatcherOwner，miuix 内部控件依赖它
    implementation("androidx.lifecycle:lifecycle-runtime-ktx:2.11.0")
    implementation("androidx.lifecycle:lifecycle-runtime-compose:2.11.0")
    implementation("androidx.activity:activity-compose:1.13.0")

    implementation(platform("androidx.compose:compose-bom:2026.09.00"))
    implementation("androidx.compose.ui:ui")
    implementation("androidx.compose.ui:ui-graphics")
    implementation("androidx.compose.ui:ui-tooling-preview")
    implementation("androidx.compose.foundation:foundation")
    implementation("androidx.compose.material3:material3:1.5.0-alpha28")

    // 液态玻璃底栏
    implementation("top.yukonga.miuix.kmp:miuix-ui-android:0.9.4")
    implementation("top.yukonga.miuix.kmp:miuix-blur-android:0.9.4")

    // NavigationEvent（miuix 内部返回处理必需，缺了会报
    // No NavigationEventDispatcher was provided）
    implementation("androidx.navigationevent:navigationevent-compose:1.1.2")

    // TensorFlow Lite：本地目标检测推理
    implementation("org.tensorflow:tensorflow-lite:2.16.1")
    // int8 / float32 模型走 CPU 即可，无需 GPU delegate，包体更小、兼容性更好
    implementation("org.tensorflow:tensorflow-lite-api:2.16.1")
    testImplementation("junit:junit:4.13.2")
    androidTestImplementation("androidx.test.ext:junit:1.2.1")
    androidTestImplementation("androidx.test.espresso:espresso-core:3.6.1")
    androidTestImplementation(platform("androidx.compose:compose-bom:2026.09.00"))
    androidTestImplementation("androidx.compose.ui:ui-test-junit4")
    debugImplementation("androidx.compose.ui:ui-tooling")
    debugImplementation("androidx.compose.ui:ui-test-manifest")
}

kotlin {
    compilerOptions {
        freeCompilerArgs.addAll(
            "-opt-in=androidx.compose.material3.ExperimentalMaterial3Api",
            "-opt-in=androidx.compose.material3.ExperimentalMaterial3ExpressiveApi",
        )
    }
}
