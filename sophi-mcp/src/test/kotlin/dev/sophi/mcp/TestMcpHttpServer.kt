package dev.sophi.mcp

import io.ktor.server.cio.CIO
import io.ktor.server.engine.EmbeddedServer
import io.ktor.server.engine.embeddedServer
import io.modelcontextprotocol.kotlin.sdk.server.Server
import io.modelcontextprotocol.kotlin.sdk.server.ServerOptions
import io.modelcontextprotocol.kotlin.sdk.server.mcpStreamableHttp
import io.modelcontextprotocol.kotlin.sdk.types.CallToolResult
import io.modelcontextprotocol.kotlin.sdk.types.Implementation
import io.modelcontextprotocol.kotlin.sdk.types.ServerCapabilities
import io.modelcontextprotocol.kotlin.sdk.types.TextContent

/**
 * Test-only fixture: an in-process ktor server hosting a tiny MCP server ("ping" -> "pong") over
 * the Streamable HTTP transport, used by [StreamableHttpMcpConnectorTest] to prove a real HTTP
 * round-trip against [StreamableHttpMcpConnector] (an actual bound port, actual HTTP requests —
 * no mocking of the transport).
 *
 * Note: the real SDK's `Application.mcpStreamableHttp(path, ...)` extension (package
 * `io.modelcontextprotocol.kotlin.sdk.server`) takes a `RoutingContext.() -> Server` factory
 * block, matching the shape used by [TestMcpServerMain]'s stdio fixture from Task 3.
 */
fun startTestMcpHttpServer(port: Int = 0): EmbeddedServer<*, *> =
    embeddedServer(CIO, port = port, host = "127.0.0.1") {
        mcpStreamableHttp(path = "/mcp") {
            Server(
                serverInfo = Implementation(name = "sophi-test-server", version = "1.0.0"),
                options = ServerOptions(capabilities = ServerCapabilities(tools = ServerCapabilities.Tools()))
            ).apply {
                addTool(name = "ping", description = "Replies pong") { _ ->
                    CallToolResult(content = listOf(TextContent("pong")))
                }
            }
        }
    }.start(wait = false)

/**
 * The port this server is listening on, once it is. Start on port 0 and read it here: picking a free port first
 * and binding it later races any other process (another test run) for it, and a failed bind is only logged on a
 * background thread. This waits for the bind and throws when it failed.
 */
fun EmbeddedServer<*, *>.boundPort(): Int = kotlinx.coroutines.runBlocking { engine.resolvedConnectors().first().port }
