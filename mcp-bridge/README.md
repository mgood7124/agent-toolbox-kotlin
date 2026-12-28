# mcp-bridge — Bidirectional MCP Service

This module exposes the tools provided by mcp through the **Model Context Protocol (MCP)** in both directions:

- **Server direction (publishing):** Exposes tools from the local Toolbox through the standard MCP protocol to external clients (Claude Desktop, Cursor, or custom clients).
- **Client direction (consuming):** Connects to remote MCP servers, wraps their tools as local `ToolDef` instances, and registers them in the Toolbox so the LLM can use them alongside local tools.

## 1. Module overview

```
mcp-bridge/                      Pure Kotlin/JVM; no Android SDK dependency; independently testable
  src/main/kotlin/com/mcp/mcpbridge/
    jsonrpc/JsonRpc.kt           JSON-RPC 2.0 envelope (request / response / error)
    McpProtocol.kt               Protocol constants and version list
    McpServer.kt                 Protocol core: exposes Toolbox as an MCP service
    McpEndpoint.kt               Text endpoint: JSON text <-> McpServer
    McpClient.kt                 MCP client: fetches remote tools and wraps them as ToolDef
    McpHttpSender.kt             HttpURLConnection sender (zero dependencies)
    JsonSchemaToParams.kt        Converts JSON Schema to local ParamSpec
```

Integration on the app side:

```
app/src/main/java/com/mcp/
  McpServerEndpoint.kt   Server entry point (reuses the Toolbox from ToolRuntimeHolder)
  McpPrefs.kt            Server toggle / Bearer token
  McpRemotePrefs.kt      Persistent remote-server list
  McpRemoteRegistry.kt   Remote connection management + tool registration (double filtering)
  McpTools.kt            mcp_list_servers / mcp_add_server / mcp_remove_server / mcp_refresh
  WebApiServer.kt        Mounts the /mcp route
```

## 2. Server direction: publish local tools

### Endpoint

`POST http://<ip>:<port>/mcp`; the request body is JSON-RPC 2.0 text.

Supported methods:

| Method | Description |
|---|---|
| `initialize` | Capability negotiation; returns protocolVersion, capabilities, and serverInfo |
| `server/discover` | Optional discovery endpoint in newer specifications; returns capabilities without a handshake |
| `tools/list` | Lists tools using `ToolCompiler.toMcp`, producing `{name, description, inputSchema}` |
| `tools/call` | Calls a tool using `Toolbox.dispatchOrThrow` |
| `ping` | Health check |
| `notifications/*` | Notifications; returns 202 with no response body |

### Key design decisions

- **No protocol-specific tool implementation:** `McpServer` depends only on `Toolbox`. Tool listing and execution reuse existing implementations. The tool set seen by the LLM and the tool set exposed through MCP therefore always match because they come from the same Toolbox.
- **Layered error semantics:**
  - Protocol errors (unknown method / missing parameters) return a JSON-RPC `error` object.
  - Tool failures (handler throws) return `result.isError = true` and `content[]`, allowing the client model to see the failure and correct its call without terminating the connection.
- **No response to notifications:** Messages without an `id` return HTTP 202 Accepted, as required by JSON-RPC 2.0.

### Access control

The `mcpRoute` has three gates:

1. **Master switch:** `McpPrefs.isEnabled` (enabled by default; when disabled, /mcp returns 404).
2. **Origin validation (DNS-rebinding protection):** Non-browser clients generally omit Origin and are allowed. Browser requests with Origin must match the Host origin or be local; otherwise the route returns 403.
3. **Bearer token (optional):** When `McpPrefs.token` is non-empty, the request must include `Authorization: Bearer <token>`.

The transport uses the port configured by `WebApiServer`. To restrict access to the local device, bind the service to `127.0.0.1` (recommended by the specification), or configure a token and use it only on a trusted LAN.

### Manual verification

```bash
# Capability negotiation
curl -s -X POST http://127.0.0.1:8080/mcp \
  -H "Content-Type: application/json" \
  -d '{"jsonrpc":"2.0","id":1,"method":"initialize"}'

# List tools
curl -s -X POST http://127.0.0.1:8080/mcp \
  -H "Content-Type: application/json" \
  -d '{"jsonrpc":"2.0","id":2,"method":"tools/list"}'

# Call a tool
curl -s -X POST http://127.0.0.1:8080/mcp \
  -H "Content-Type: application/json" \
  -d '{"jsonrpc":"2.0","id":3,"method":"tools/call","params":{"name":"calculator","arguments":{"expression":"(2+3)*4"}}}'

# Include a token, if configured
curl -s -X POST http://127.0.0.1:8080/mcp \
  -H "Authorization: Bearer <token>" \
  -H "Content-Type: application/json" \
  -d '{"jsonrpc":"2.0","id":4,"method":"tools/list"}'
```

## 3. Client direction: consume remote services

### Flow

```
McpClient.initialize()    -> handshake
McpClient.listTools()     -> fetch remote tools (automatically follows nextCursor)
McpClient.wrapAsToolDefs  -> wrap each remote tool as a local ToolDef
                           name: remote_<serverId>_<toolName>
McpRemoteRegistry         -> register tools in Toolbox after filtering
```

### Double filtering for visibility

Remote tools, like local tools, must pass both filters:

1. **Global `ToolPrefs` switch:** Users can enable or disable each tool on the Tools page.
2. **Preset allowlist:** In minimal / PTC modes, remote tools not on the allowlist are hidden by default.

When the preset changes, `PresetRuntime.applyToolFilter` clears and rescans the Toolbox. It then calls `remoteRegistry.reregisterFromCache()` to restore remote tools from the in-memory cache without making network requests.

### Management tools available to the agent

| Tool | Description |
|---|---|
| `mcp_list_servers` | List configured remote servers |
| `mcp_add_server` | Add a server and fetch its tools immediately |
| `mcp_remove_server` | Remove a server and unregister its tools |
| `mcp_refresh` | Fetch tools again (refresh all servers if no ID is provided) |

## 4. Tests

```bash
./gradlew :mcp-bridge:test
```

Coverage:

- `McpServerTest`: version negotiation, tools/list shape, successful and failed tools/call, ping, unknown methods, notification semantics, `McpEndpoint` JSON text round trips, and `explicitNulls` behavior.
- `McpClientTest`: handshake, tool fetching, calls, error wrapping, ToolDef wrapping, and schema conversion.
- `McpHttpRoundTripTest`: **end-to-end HTTP**. The JDK built-in HttpServer hosts /mcp and exercises the complete `McpServer -> McpEndpoint -> HTTP -> McpHttpSender -> McpClient -> ToolDef` path, including Bearer-token rejection.

## 5. Possible extensions

Only the **Tools primitive** is currently implemented. MCP provides additional primitives and extensions that can be added as needed:

| Capability | Implementation point | Description |
|---|---|---|
| `Resources` | Add `resources/list` and `resources/read` to `McpServer.handle` | Expose files, sessions, and logs as read-only context |
| `Prompts` | Add `prompts/list` and `prompts/get` | Expose presets and skill documentation as templates |
| `Elicitation` | Requires a reverse channel | Let the server request additional user information; could connect to the existing `ask_user` tool |
| `Tasks` extension | Integrate `async_task_*` | Make long-running tasks asynchronous to avoid blocking tools/call |
| `listChanged` notification | SSE push | Notify connected clients when the tool set changes |
| stdio transport | Add a transport implementation | Use when launched by an external process (Termux / desktop); currently only HTTP is supported |
| OAuth 2.1 | Replace Bearer authentication | Required by the specification for remote MCP authentication; can be deferred for LAN-only use |

HTTP is currently the only transport implementation (`McpHttpSender`). The previously documented `McpTransport` interface and in-memory channel had no callers or implementations and were removed as dead code. Design an interface for stdio only when that transport is actually needed.

## 6. Design alignment

- **Stateless protocol:** Aligns with newer MCP specifications by removing mandatory handshakes and session IDs. Each request is self-contained; `initialize` remains available for older clients.
- **Seam pattern:** The transport layer follows the `CapabilitySeam` interface-plus-provider pattern used elsewhere in the project, consistent with the filesystem, shell, and subprocess seams.
- **Single source of truth:** The server reuses the Toolbox from `ToolRuntimeHolder`; the client registers remote tools in that same Toolbox. The LLM view, MCP-exposed view, and user-toggle view therefore remain consistent. A tool disabled by the user cannot remain callable through MCP.
