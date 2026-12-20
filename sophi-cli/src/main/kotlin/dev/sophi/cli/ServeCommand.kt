package dev.sophi.cli

import com.github.ajalt.clikt.core.CliktCommand
import com.github.ajalt.clikt.parameters.options.default
import com.github.ajalt.clikt.parameters.options.flag
import com.github.ajalt.clikt.parameters.options.option
import com.github.ajalt.clikt.parameters.types.int
import dev.sophi.sdk.openai.OpenAiApi
import dev.sophi.sdk.openai.OpenAiServer
import dev.sophi.sdk.openai.OpenAiToken
import kotlinx.coroutines.awaitCancellation
import java.net.BindException
import java.net.InetAddress
import java.nio.file.Path

/**
 * `sophi serve --openai`: the root command does the work, since it owns the provider options and settings
 * (`sophi --model x serve --openai` works too); this only holds the serve options.
 */
class ServeCommand : CliktCommand(name = "serve", help = "Serve SoPhi to other apps. --openai: an OpenAI-compatible API (Open WebUI, Raycast, editors)") {
    internal val openai: Boolean by option("--openai", help = "Serve /v1/models and /v1/chat/completions").flag()
    internal val port: Int by option("--port", help = "Port to listen on").int().default(OpenAiServer.DEFAULT_PORT)
    internal val host: String by option("--host", help = "Address to listen on; the default is this computer only").default("127.0.0.1")

    override fun run() = Unit
}

internal fun serveBanner(baseUrl: String, tokenFile: Path, models: List<String>, host: String): String = buildString {
    appendLine("SoPhi's OpenAI-compatible API is running.")
    appendLine("  Base URL: $baseUrl")
    appendLine("  API key:  the token in $tokenFile")
    appendLine("  Models:   ${models.joinToString(", ")}")
    appendLine("Tools run here under your permission rules. Nobody can approve a call over the API, so calls that need your yes are refused.")
    if (!runCatching { InetAddress.getByName(host).isLoopbackAddress }.getOrDefault(false))
        appendLine("Listening on $host: other computers can reach it, and anyone with the token can use SoPhi's tools.")
    append("Ctrl+C stops it.")
}

/** Serves [cli]'s runtime until the process is stopped; a taken port is reported, not thrown. */
internal suspend fun serveOpenAi(cli: CliRuntime, serve: ServeCommand) {
    val api = OpenAiApi(cli.runtime)
    val server = try {
        OpenAiServer(api, OpenAiToken.loadOrCreate(), serve.host, serve.port).start()
    } catch (e: BindException) {
        System.err.println("Can't listen on ${serve.host}:${serve.port} (${e.message}). Pick another port with --port.")
        return
    }
    println(serveBanner(server.baseUrl, OpenAiToken.DEFAULT_PATH, api.modelIds(), serve.host))
    try { awaitCancellation() } finally { server.close() }
}
