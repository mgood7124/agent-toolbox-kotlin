plugins {
    id("com.android.application")
    id("org.jetbrains.kotlin.android")
    // kotlinx.serialization：与根 build.gradle.kts 的 Kotlin 版本(2.1.20)保持一致。
    // 注意：序列化插件版本由根目录统一声明，这里 apply 即可，不要另写版本号。
    id("org.jetbrains.kotlin.plugin.serialization")
}

android {
    namespace = "com.mcp"
    compileSdk = 36
    ndkVersion = "26.1.10909125"

    // 显式声明 assets 源目录，确保 skills 子目录被打包到 APK
    sourceSets {
        getByName("main") {
            assets.srcDirs("src/main/assets")
        }
    }

    defaultConfig {
        applicationId = "com.mcp"
        minSdk = 24
        targetSdk = 36
        // 每次改动都抬一次 versionCode：
        // 同版本号覆盖安装时，部分安装器会因「已安装相同版本」而静默跳过（装完看到仍是旧界面），
        // 排查时又极难分辨是「没装新包」还是「代码没生效」。抬号后一看版本就知道。
        versionCode = 18
        versionName = "1.0.17"
    }

    // CI restores this private keystore from GitHub Actions secrets. The local
    // default keeps ordinary developer builds usable when no CI secrets exist.
    val ciStorePassword = System.getenv("RELEASE_KEYSTORE_PASSWORD") ?: "android"
    val ciKeyPassword = System.getenv("RELEASE_KEY_PASSWORD") ?: "android"
    signingConfigs {
        getByName("debug") {
            storeFile = file("ci-debug.keystore")
            storePassword = ciStorePassword
            keyAlias = "androiddebugkey"
            keyPassword = ciKeyPassword
        }
    }

    buildTypes {
        release {
            isMinifyEnabled = true
            proguardFiles(
                getDefaultProguardFile("proguard-android-optimize.txt"),
                "proguard-rules.pro"
            )
            signingConfig = signingConfigs.getByName("debug")
            ndk {
                abiFilters.add("arm64-v8a")
            }
        }
        debug {
            ndk {
                abiFilters.add("arm64-v8a")
            }
        }
    }

    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }

    // 打包排除：BouncyCastle 系列 jar 在 META-INF/versions/9 下各带一份
    // OSGI-INF/MANIFEST.MF（多版本 jar 的 OSGi 元数据），彼此同名冲突。
    // 这些文件只服务 OSGi 容器，Android 用不到，排除即可。
    // 同理排除各类签名文件（.SF/.RSA/.DSA），避免「无效签名」类打包错误。
    packaging {
        resources {
            excludes += setOf(
                "META-INF/versions/9/OSGI-INF/MANIFEST.MF",
                "META-INF/*.SF",
                "META-INF/*.DSA",
                "META-INF/*.RSA",
            )
        }
        jniLibs {
            // 必须解压 .so 到 nativeLibraryDir：PRoot 与 LiteRT NPU 都是**按文件路径**
            // 读取 libproot.so / libproot_loader.so / 厂商 NPU 库（见 ProotEnvironment.nativeFile），
            // 而不是走 System.loadLibrary。AGP 8+ 默认 useLegacyPackaging=false（.so 留在 APK 里
            // 不落地），所以这里显式置 true —— 与 AndroidManifest 的
            // android:extractNativeLibs="true" 保持一致，同时消除构建期那条
            // 「PackagingOptions.jniLibs.useLegacyPackaging should be set to true」警告。
            useLegacyPackaging = true
        }
    }

    buildFeatures {
        viewBinding = false
    }

    // 本地 JVM 单测：android.util.Log 等桩方法返回默认值（否则 JsEngine 单测会抛 "not mocked"）
    testOptions {
        unitTests.isReturnDefaultValues = true
    }

}

dependencies {
    // 核心会话编排、技能仓库与提示词组合器
    implementation(project(":core"))
    implementation(project(":data"))
    // LLM 后端与 DeepSeek 协议层
    implementation(project(":llm"))
    implementation("androidx.core:core-ktx:1.15.0")
    implementation("androidx.appcompat:appcompat:1.7.0")
    implementation("com.google.android.material:material:1.14.0")
    // M3 Expressive 的弹簧动效只有 Compose 侧有公开 API；Views/MDC 这一侧要自己用
    // SpringAnimation 实现（见 MotionSpring.kt）。material 只传递依赖到 1.0.0，
    // 这里的 API 需要 1.1.0，显式声明以免版本被钉在旧值上。
    implementation("androidx.dynamicanimation:dynamicanimation:1.1.0")
    // material 1.14.0 起不再传递依赖 documentfile；本项目 SAF 能力直接使用它，显式声明
    implementation("androidx.documentfile:documentfile:1.0.1")
    implementation("androidx.constraintlayout:constraintlayout:2.2.1")
    // 侧滑抽屉（底栏/抽屉双模式，设置里可切）：material 传递依赖，按本仓库规范显式声明
    implementation("androidx.drawerlayout:drawerlayout:1.1.1")
    implementation("androidx.recyclerview:recyclerview:1.3.2")
    // 协程：发消息改用 Coroutine + Flow（PoW 后台求解带进度、SSE 流式收集）
    implementation("org.jetbrains.kotlinx:kotlinx-coroutines-android:1.10.2")
    // XZ decoder used to unpack the fixed Debian rootfs on API 24+.
    implementation("org.tukaani:xz:1.10")
    // 内嵌 HTTP 服务器（桌面端 Web 客户端）：静态资源 + JSON API + SSE，与 ChatBridge 同进程
    implementation("org.nanohttpd:nanohttpd:2.3.1")
    // BouncyCastle：运行时生成自签名证书（Web 服务 HTTPS 需要）。
    // 只用到 bcpkix（证书构造）+ bcprov（RSA/摘要，由 bcpkix 传递引入）。
    implementation("org.bouncycastle:bcpkix-jdk18on:1.78.1")
    // 安全加密：Token 加密存储于 Android Keystore（AES-256-GCM）
    implementation("androidx.security:security-crypto:1.1.0-alpha06")
    // 二维码生成：微信登录扫码用（ZXing core 纯算法，无相机权限）
    implementation("com.google.zxing:core:3.5.3")
    // 工具编译器：自定义 MCP 工具（DSL + 注解），自动生成喂给 LLM 的工具定义并分发执行
    implementation(project(":tool-compiler"))
    // MCP 双向服务：本地工具发射（Server）+ 远程 MCP 工具接收（Client）
    implementation(project(":mcp-bridge"))
    // 端侧文本嵌入（ONNX Runtime + bge-small-zh 等小模型）：记忆库的真语义向量通道。
    implementation(project(":embed"))
    // LiteRT-LM 本地模型后端（离线推理）
    implementation(project(":litert"))
    // MNN-LLM 本地模型后端（复用 MNN Chat 预编译 native 库）
    implementation(project(":mnn"))
    // kotlinx.serialization-json：结构化 JSON 解析（替代 org.json，类型安全、编译期检查、无反射）。
    // 版本与 tool-compiler 对齐为 1.8.0（序列化插件 2.1.20 兼容）。
    implementation("org.jetbrains.kotlinx:kotlinx-serialization-json:1.8.0")
    // Mozilla Rhino：run_code 的 JS 分支 in-JVM 执行引擎（P1-C；替代 PRoot+Python 跨进程 IPC）
    implementation("org.mozilla:rhino:1.7.15")
    // Xposed Bridge API：编译期仅供类型检查，运行时由 LSPosed / Xposed 框架提供。
    // 必须 compileOnly —— 打进 APK 会与框架里的同名类冲突（模块 APK 被注入目标进程时
    // 框架的 boot classloader 优先）。见 app/src/main/assets/xposed_init。
    compileOnly("de.robv.android.xposed:api:82")
    testImplementation("junit:junit:4.13.2")
    // 单元测试必须用**真的** org.json：android.jar 里只有桩，且本项目开了
    // unitTests.isReturnDefaultValues = true，桩方法一律返回 null ——
    // JSONObject(...) 直接是 null，于是任何渲染 messages 的用例都崩在 NPE 上，
    // 看起来像业务 bug，实际是测试环境（曾让 6 个 plan 用例长期假红）。
    // 该依赖只进单元测试 classpath，不进 APK。
    testImplementation("org.json:json:20240303")
}
    
    kotlin {
        compilerOptions {
            jvmTarget.set(org.jetbrains.kotlin.gradle.dsl.JvmTarget.JVM_17)
        }
    }

    // ── 单元测试要读 res/ 源码做断言（SettingsTypographyTest 等）──
    //
    // Gradle 默认不知道这些测试依赖 res/ 与 assets/ 的内容：改了 layout 而测试类字节码没变，
    // testDebugUnitTest 会被判 UP-TO-DATE 直接跳过 —— 测试永远绿，等于没写。
    // 这里把两个目录声明成测试任务的输入，改布局就会触发重跑（单测几秒，代价可接受）。
    tasks.withType<org.gradle.api.tasks.testing.Test>().configureEach {
        inputs.dir("src/main/res").withPropertyName("layoutSources")
        inputs.dir("src/main/assets").withPropertyName("assetSources")
    }
