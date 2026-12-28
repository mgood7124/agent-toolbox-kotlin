# ============================================================
# kotlinx.serialization ProGuard / R8 规则
# 迁移背景：用 kotlinx.serialization 替代 Android 自带的 org.json。
# release 构建开启 minify(R8)，必须保留所有 @Serializable 领域模型
# 及其编译期生成的序列化器（Companion.serializer / *Serializer），
# 否则运行时会抛 MissingFieldException / SerializationException 或
# NoSuchFieldException（序列化器被混淆/裁剪）。
# ============================================================

# 保留注解、内部类与泛型签名（kotlinx.serialization 在运行时按类型查找序列化器，
# 依赖 @Serializable 注解与 Companion 的泛型信息）。
-keepattributes *Annotation*, InnerClasses, Signature

# 保留 kotlinx.serialization 运行时与编译器生成的代码。
-keep class kotlinx.serialization.** { *; }
-dontwarn kotlinx.serialization.**

# 保留 com.mcp 下所有 @Serializable 类的 Companion 对象（持有 serializer 单例）。
-keepclassmembers class com.mcp.** {
    *** Companion;
}

# 保留 serializer() 入口（运行时按类型查找序列化器）。
-keepclasseswithmembers class com.mcp.** {
    kotlinx.serialization.KSerializer serializer(...);
}

# 保留手写/生成的 Serializer 单例（实现 KSerializer 的类）。
-keepclassmembers class com.mcp.** {
    *** Serializer;
}

# 保留 @Serializable 标注的类本身及其成员，避免被整体移除或混淆破坏字段名映射。
# 覆盖本次迁移的模型（跨模块，库模块的 consumer rules 之外仍在此兜底）：
#   com.mcp.core.chat.ChatMessage / ToolCallData   (:core)
#   com.mcp.deepseek.DeepSeekApi.ChatSession       (:llm)
#   com.mcp.TodoTask.TodoTask / TodoStatus(enum)   (:app)
#   com.mcp.skill.SkillDefinition                  (:app)
-keepclasseswithmembers @kotlinx.serialization.Serializable class * {
    *;
}

# ============================================================
# Rhino（org.mozilla:rhino，run_code 的 JS 引擎）的 java.beans 缺失
# ============================================================
# release 开启 minify(R8) 后构建失败：
#   Missing class java.beans.BeanDescriptor
#     (referenced from: org.mozilla.javascript.JavaToJSONConverters.lambda$static$4)

# 根因：java.beans.* 是 **Java SE** 的类，Android 平台根本没有。Rhino 的
# JavaToJSONConverters（Java 对象 → JSON 的转换器）静态引用了它们，所以只要 R8 扫到
# 这个类就报缺失。debug 变体不跑 R8，故此前一直没暴露。

# 为什么 -dontwarn 是安全的（而不是掩盖真实问题）：
#   唯一引用点是 JavaToJSONConverters，即「把宿主 Java 对象转成 JSON」这条路径；
#   而 JsEngine 初始化时设了 `cx.setClassShutter { false }`（deny-all），
#   JS 侧根本访问不到任何 Java 类，走不到那条转换路径。宿主能力只经 _dispatch 一个
#   BaseFunction 进入，转换发生在 Kotlin 侧而非 JS 侧。
#   即-Rhino 里这些引用在 Android 上是不可达代码，删掉无行为影响。
#   若哪天 JS 真要拿到 Java 对象，必须换成 org.json 之类 Android 原生方案，而不是
#   去掉这两处 setClassShutter / 引入 java.beans 兼容层。
-dontwarn java.beans.**
-dontwarn org.mozilla.javascript.JavaToJSONConverters

# ============================================================
# Xposed 模块入口（release 开启 R8 后必须保留）
# ============================================================
# assets/xposed_init 里的 com.mcp.xposed.DeepSeekHook 由 LSPosed 反射加载，
# 不在 AndroidManifest 的组件表里，R8 会当成无引用类删掉；模块侧还通过反射
# 访问 Compose / 业务类，入口链路上的成员名同样不能改。ContentProvider 虽在
# manifest 中声明，但一起 keep 可避免跨进程 Bundle key 相关的成员被裁剪。
-keep class com.mcp.xposed.** { *; }
-keepclassmembers class com.mcp.xposed.** { *; }
