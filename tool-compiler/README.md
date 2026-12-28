# tool-compiler — Custom MCP Tool Compiler for LLMs

This module compiles ordinary Kotlin functions or a few lines of DSL into **tool definitions (JSON Schema) for an LLM**. It also parses tool calls returned by the LLM, dispatches their execution, and formats results for the model.

- Pure Kotlin/JVM (Kotlin 2.1.20 + kotlinx.serialization); **no Android SDK dependency**. It can be run and tested independently on desktop.
- Two output formats: `toOpenAi()` produces OpenAI / DeepSeek-compatible `tools`; `toMcp()` produces Model Context Protocol `tools`.
- Two simple tool-definition styles:
  - **DSL:** `tool("name") { ... }`, type-safe and supports suspend functions.
  - **Annotations:** Add `@Tool` and `@Param` to ordinary functions with minimal boilerplate. Functions are discovered using `java.lang.reflect` for Android compatibility.

## 1. Define a tool

### DSL style (recommended; supports suspend functions and complex logic)

```kotlin
val calculator = tool("calculator") {
    description = "Evaluate a math expression, supporting + - * / %, parentheses, and unary minus"
    string("expression") { description = "Expression to evaluate, e.g. (2+3)*4" }
    handler { args ->
        val expr = args["expression"]!!.jsonPrimitive.content
        evalMath(expr).toString()
    }
}
```

Supported parameter types: `string / integer / number / boolean / array(element) / obj { ... }`. Each parameter can define `description`, `required` (defaults to true), `enumValues`, and `default(...)`.

### Annotation style (add annotations to existing functions)

```kotlin
class MyTools {
    @Tool("greet", "Greet someone")
    fun greet(@Param(name = "name", description = "Name of the person") name: String): String = "Hello, $name!"
}

// Register
ToolScanner.scan(MyTools()).forEach { box.register(it) }
```

> Annotated methods must be **ordinary (non-suspend) functions**. Use the DSL for suspend functions.
> Parameter names are taken from `@Param(name=)` when provided; otherwise, the compiler parameter name is used. This module enables `-java-parameters`.

## 2. Register, compile, and dispatch

```kotlin
val box = Toolbox().apply {
    registerAll(calculator(), currentTime())
    ToolScanner.scan(MyTools()).forEach { register(it) }
}

// Compile definitions for the LLM
val toolsJson = ToolCompiler.toOpenAi(box.all())      // OpenAI / DeepSeek function calling
val mcpJson   = ToolCompiler.toMcpToolsList(box.all()) // MCP tools/list

// The framework parses arguments, executes the tool, and formats the result
runBlocking {
    val result = box.dispatch("calculator", """{"expression":"(2+3)*4-1"}""")
}
```

For unknown tools and execution exceptions, `dispatch` catches the error and returns `{"error":"..."}` text. **A single failed tool call will not crash the entire conversation.**

## 3. Integrate with the existing DeepSeek chat client

The existing `DeepSeekApi.sendMessage` uses a reverse-engineered private endpoint, `/api/v0/chat/completion`, whose request body uses `prompt / thinking_enabled / search_enabled`. It does **not natively support OpenAI-style `tools`**. There are two integration paths:

1. **Official OpenAI-compatible endpoint (recommended first).** Put `ToolCompiler.toOpenAi(box.all())` in the `tools` field of the request body sent to DeepSeek's official `POST /v1/chat/completions` endpoint. Parse `tool_calls` from the response, execute them with `box.dispatch(...)`, send the results back as `role: "tool"` messages, and repeat until the LLM stops requesting tools.

2. **Reuse the reverse-engineered endpoint.** Add a custom `tools` field to the `sendMessage` body (server acceptance is unconfirmed for this reverse-engineered protocol) and parse tool-call fragments from the SSE stream. This is adapter work and should wait until the official endpoint is working.

Either way, the module's generated tool JSON and `dispatch` implementation do not need to change. Only the pipeline that sends definitions to the model and receives calls differs.

## 4. Build, run, and test

```bash
# Standalone desktop build (no Android SDK required):
./gradlew -c tool-compiler/settings.gradle.kts run     # Show compiled tool definitions and simulate calls
./gradlew -c tool-compiler/settings.gradle.kts test    # Run unit tests

# From the Android project (Android SDK required):
./gradlew :tool-compiler:test
./gradlew :app:assembleDebug
```

The `app` module depends on this module through `implementation(project(":tool-compiler"))`.
