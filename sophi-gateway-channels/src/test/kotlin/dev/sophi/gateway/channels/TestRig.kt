package dev.sophi.gateway.channels

import dev.sophi.gateway.GatewayHost
import dev.sophi.gateway.GatewayIn
import dev.sophi.gateway.GatewayOut
import dev.sophi.gateway.GatewayResult
import dev.sophi.gateway.People
import dev.sophi.gateway.discord.DiscordGateway
import dev.sophi.gateway.discord.DiscordPort
import dev.sophi.gateway.discord.DiscordState
import dev.sophi.gateway.discord.TokenStore
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.withTimeout
import java.nio.file.Path
import java.util.concurrent.CopyOnWriteArrayList
import kotlin.io.path.createTempDirectory

class FakeHost(var result: (GatewayIn) -> GatewayResult = { GatewayResult.Sent("s1") }) : GatewayHost {
    override val out = MutableSharedFlow<GatewayOut>(extraBufferCapacity = 64)
    val received = CopyOnWriteArrayList<GatewayIn>()
    override suspend fun receive(m: GatewayIn): GatewayResult { received += m; return result(m) }
}

class MemoryTokens(var token: String?) : TokenStore {
    override fun get() = token
    override fun save(token: String) { this.token = token }
    override fun remove() { token = null }
}

/** A [DiscordGateway] over [port], the way the companion would build one per channel. */
class GatewayRig(
    port: (CoroutineScope) -> DiscordPort,
    fetch: (DiscordPort) -> (suspend (String, Long, Path) -> Result<Path>),
    transcribe: (suspend (Path) -> Result<String>)? = null,
) {
    val dir: Path = createTempDirectory("channels")
    val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    val port = port(scope)
    val host = FakeHost()
    val state = DiscordState(dir.resolve("pairing.json"))
    val people = People(dir.resolve("people.json"))
    val gateway = DiscordGateway(
        client = this.port, state = state, people = people, tokens = MemoryTokens("x"),
        transcribe = { transcribe }, photoText = { "TEXT" }, inbox = dir.resolve("inbox"), log = dir.resolve("log"),
        scope = scope, fetch = fetch(this.port), newCode = { "123456" },
    ).also { it.bind(host); it.start() }
}

suspend fun eventually(ms: Long = 5_000, check: () -> Boolean) = withTimeout(ms) { while (!check()) delay(20) }
