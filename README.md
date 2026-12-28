<div align="center">

# mcp

**AI agent tool execution environment for Android**

DeepSeek chat client · Bash interpreter · MCP tool compiler

[![CI Build](https://github.com/mgood7124/agent-toolbox-kotlin/actions/workflows/build.yml/badge.svg)](https://github.com/mgood7124/agent-toolbox-kotlin/actions/workflows/build.yml)
[![Version](https://img.shields.io/badge/version-1.0.1-blue)](https://github.com/mgood7124/agent-toolbox-kotlin/releases)
[![Android](https://img.shields.io/badge/Android-7.0%2B-green)](https://developer.android.com/)
[![Kotlin](https://img.shields.io/badge/Kotlin-1.9.22-blueviolet)](https://kotlinlang.org/)
[![License](https://img.shields.io/badge/license-Research-orange)](LICENSE)

</div>

> **Language notice:** English is the primary language for project-maintained documentation, source comments, tests, and user-facing text. Intentional localization resources and unmodified third-party/vendor content are preserved in their original languages.

---

## Project statistics

| Metric | Value |
|---|---|
| Modules | 8 (`app` / `core` / `data` / `llm` / `tool-compiler` / `mcp-bridge` / `litert` / `mnn`) |
| Tools | 50+ (file operations / Bash / HTTP / browser / WeChat / subagents, etc.) |
| Subagent types | 8 (EXPLORE / EDIT / TEST / DEBUG / DOCS / REVIEW / SEARCH / CHANNEL) |
| Minimum Android version | Android 7.0 (API 24+) |
| Build system | Gradle + Kotlin DSL |

---

## Architecture overview

```mermaid
graph TD
    A[Android App] --> B[LLM Backend]
    A --> C[Tool System]
    A --> D[Multi-Agent Orchestration]
    B --> B1[Native Protocol]
    B --> B2[OpenAI Compatible]
    C --> C1[File Operations]
    C --> C2[Bash Interpreter]
    C --> C3[HTTP Requests]
    C --> C4[Browser Automation]
    C --> C5[WeChat Bridge]
    D --> D1[Main Agent]
    D --> D2[Subagent Pool]
```

**Dependency direction:** `:app → :data → :core`, `:app → :llm → :core`, `:app → :mcp-bridge`, `:app → :litert → :llm`, and `:app → :mnn → :llm`. Reverse dependencies are not allowed. See [AGENTS.md](AGENTS.md) §2.2 for the complete constraints and mandatory checks.

---

## Core capabilities

### LLM chat client

```kotlin
// Multi-turn conversations + reasoning mode + web search
val client = LLMClientFactory.create(BackendType.NATIVE)
val response = client.chat(
    messages = history,
    thinkingEnabled = true,
    searchEnabled = true
)
```

- Multi-turn conversation context
- Reasoning mode with a visible reasoning process
- Web-search augmentation
- SSE streaming responses
- Keystore-backed AES-256-GCM encrypted storage

### Bash interpreter

```bash
# Statically compiled ARM64 Bash 5.2.37
./gradlew test           # Run tests
grep -r "TODO" app/src   # Search source code
find . -name "*.kt"      # Find Kotlin files
```

- Statically linked; no external runtime dependencies
- Full shell syntax (pipes / redirection / variables / loops)
- 300-second timeout
- Unified stdout/stderr capture

### MCP tool compiler

```kotlin
@Tool(name = "read_file", description = "Read file contents")
fun readFile(path: String): String {
    return File(path).readText()
}
```

- DSL- and annotation-based definitions
- Compiles definitions into executable code
- Supports OpenAI and MCP schemas
- Tool registry (`Toolbox`)

### Multi-agent orchestration

```mermaid
sequenceDiagram
    participant U as User
    participant M as Main Agent
    participant S as Subagent
    U->>M: Task request
    M->>S: Delegate task
    S-->>M: Execution result
    M-->>U: Consolidated response
```

- Main agent plus 8 subagent types
- Tool allowlist isolation
- Task-list progression
- Parallel and sequential orchestration

### WeChat bridge

```
+-----------------+     +-----------------+
| Native direct   |     | Official PRoot  |
| connection      |     | plugin          |
| (lightweight)   |     | (full routing)  |
+--------+--------+     +--------+--------+
         |                       |
         +-----------+-----------+
                     |
              +------v-------+
              | Message poll |
              | (30s interval)|
              +--------------+
```

- Native OpenClawWeChat connection
- Official Debian PRoot plugin
- Multi-account session isolation
- Polling-based message reception

---

## Project structure

```
agent-toolbox-kotlin/
├── app/                  # Main application module
│   ├── src/main/java/    #   Application source (UI / tools / agents / WeChat)
│   ├── jni/bash/         #   Statically compiled Bash 5.2.37 binary
│   └── src/main/assets/skills/  # Built-in skill packages
├── core/                 # Core foundations (LogStore / ChatMessage / SystemPromptComposer)
├── data/                 # Local persistence layer (LocalStore)
├── llm/                  # LLM backends and protocol adapters (DeepSeek / OpenAI-compatible)
├── tool-compiler/        # MCP tool compiler (pure Kotlin/JVM)
├── mcp-bridge/           # Bidirectional MCP bridge (local tool publishing + remote tool receiving)
├── litert/               # LiteRT-LM local model backend (offline inference)
├── docs/                 # Architecture documentation
├── scripts/              # Build helper scripts
└── gradle/               # Gradle Wrapper
```

---

## Getting started

```bash
# Clone the repository
git clone https://github.com/mgood7124/agent-toolbox-kotlin.git
cd agent-toolbox-kotlin

# Build the debug APK
./gradlew assembleDebug

# Run unit tests
./gradlew test

# Run code checks
./gradlew ktlintCheck
```

**Requirements:**
- JDK 17+
- Android SDK (compileSdk 34+)
- Android 7.0+ device (API 24+)

---

## Documentation

| Document | Description |
|---|---|
| [AGENTS.md](AGENTS.md) | Repository contract: dependency direction, protected areas, and required code-change procedures |
| [tool-compiler/README.md](tool-compiler/README.md) | Detailed MCP tool compiler API documentation |
| [scripts/README.md](scripts/README.md) | Build helper scripts (AArch64 AAPT2 / Kotlin checks / architecture validation) |
| [app/jni/README.md](app/jni/README.md) | JNI bridge and static Bash build notes |
| [app/src/main/assets/skills/](app/src/main/assets/skills/) | Built-in skill documentation (Git / Excel / SMB / GitHub Actions, etc.) |

---

## Contributing

Issues and pull requests are welcome!

**Workflow:**
1. Fork this repository.
2. Create a feature branch (`git checkout -b feature/amazing-feature`).
3. Commit your changes (`git commit -m 'feat: add amazing feature'`).
4. Push the branch (`git push origin feature/amazing-feature`).
5. Open a pull request.

**Code standards:**
- Pass CI checks (GitHub Actions).
- Follow Kotlin conventions (`ktlint`).
- Include unit tests for new features.
- Update relevant documentation.

---

## Version history

| Version | Date | Changes |
|---|---|---|
| **v1.0.1** | Current | Coroutine refactoring, encrypted token storage, reduced runtime dependencies |
| **v1.0.0** | 2026-07-23 | Initial stable release: LLM client, Bash, and MCP compiler |

---

## License

This project is provided for learning and research purposes only. **Commercial use and abuse are strictly prohibited.**

- Do not use this project or derivative code for commercial purposes.
- Do not use it for unlawful activities.
- Do not abuse the DeepSeek private API or violate its terms of service.
- Users are solely responsible for their use of the software and any resulting legal consequences.

See [LICENSE](LICENSE) for details.

---

<div align="center">

**Maintainer:** Aasdqwe1 | **Email:** qq3044672287@hotmail.com | **GitHub:** [mgood7124/agent-toolbox-kotlin](https://github.com/mgood7124/agent-toolbox-kotlin)

</div>
