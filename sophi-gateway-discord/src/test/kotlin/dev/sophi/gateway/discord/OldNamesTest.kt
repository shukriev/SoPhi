@file:Suppress("DEPRECATION")

package dev.sophi.gateway.discord

import dev.sophi.gateway.People
import dev.sophi.gateway.chat.ChatPort
import dev.sophi.gateway.chat.ChatStatus
import io.kotest.core.spec.style.FunSpec
import io.kotest.matchers.shouldBe
import io.kotest.matchers.types.shouldBeInstanceOf
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.runBlocking
import kotlin.io.path.createTempDirectory

/** The names the companion still uses keep compiling, and Discord is one [ChatPort] like the others. */
class OldNamesTest : FunSpec({
    test("the old Discord names still build a gateway the way the companion does") {
        val dir = createTempDirectory("old-names")
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
        val tokens = object : TokenStore {
            override fun get(): String? = null
            override fun save(token: String) {}
            override fun remove() {}
        }
        val gateway: DiscordGateway = DiscordGateway(
            client = DiscordClient({ tokens.get() }, scope),
            state = DiscordState(dir.resolve("phone.json")),
            people = People(dir.resolve("people.json")),
            tokens = tokens,
            transcribe = { null },
            photoText = { null },
            inbox = dir.resolve("inbox"),
            log = dir.resolve("phone.log"),
            scope = scope,
        )
        // Kotlin can't reach nested classes through a typealias: the companion's DiscordStatus.Connected becomes ChatStatus.Connected.
        val status: DiscordStatus = gateway.status.value
        status.shouldBeInstanceOf<ChatStatus.Offline>().reason shouldBe null
        listOf(VOICE_NEEDS_MODEL, VOICE_TOO_LONG, TAKES_TEXT_VOICE_PHOTOS, CANT_READ_PHOTOS, QUESTION_ENDED_MEMBER).all { it.isNotBlank() } shouldBe true
        scope.cancel()
    }

    test("the Discord client says it is Discord and reads only Discord's own attachments") {
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
        val client: ChatPort = DiscordClient({ "t" }, scope)
        client.service shouldBe "discord"
        runBlocking { client.fetch("https://evil.example/a.png", 10, createTempDirectory("f").resolve("a.png")) }.isFailure shouldBe true
        scope.cancel()
    }
})
