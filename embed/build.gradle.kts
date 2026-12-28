plugins {
        id("com.android.library")
        id("org.jetbrains.kotlin.android")
    }
    
    android {
        namespace = "com.mcp.embed"
        compileSdk = 36
    
        defaultConfig {
            // onnxruntime-android 从 API 21 起支持；与本模块无关的 native 库由 Gradle 合并。
            minSdk = 24
        }
    
        compileOptions {
            sourceCompatibility = JavaVersion.VERSION_17
            targetCompatibility = JavaVersion.VERSION_17
        }
    }
    
    dependencies {
        // ONNX Runtime：端侧推理引擎，官方 Android 包自带 arm64-v8a / armeabi-v7a / x86_64 的 native 库。
        // 体积约 3~5MB（每 ABI），换来的是「完全离线、无网关、无 pip」的真语义嵌入。
        api("com.microsoft.onnxruntime:onnxruntime-android:1.19.2")
        implementation("org.jetbrains.kotlinx:kotlinx-coroutines-core:1.10.2")
    
        testImplementation("junit:junit:4.13.2")
    // 单元测试里 android.jar 的 org.json 是**桩**（方法体为空/抛 not mocked）。
    // BertTokenizer 解析 tokenizer.json 全靠 org.json，不引真实实现根本测不了。
    // 这条依赖只进测试 classpath，不进 APK。
    testImplementation("org.json:json:20240303")
    }
    
    kotlin {
        compilerOptions {
            jvmTarget.set(org.jetbrains.kotlin.gradle.dsl.JvmTarget.JVM_17)
        }
    }
    