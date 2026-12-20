package dev.sophi.gateway.slack

import dev.sophi.gateway.GatewayIn
import dev.sophi.gateway.GatewayOut
import dev.sophi.gateway.GatewayResult
import dev.sophi.gateway.channels.FakeHttp
import dev.sophi.gateway.channels.FakeWebSocket
import dev.sophi.gateway.channels.GatewayRig
import dev.sophi.gateway.channels.eventually
import dev.sophi.gateway.channels.ok
import dev.sophi.gateway.channels.voiceNotHeard
import dev.sophi.gateway.discord.ActionRow
import dev.sophi.gateway.discord.Button
import dev.sophi.gateway.discord.DiscordStatus
import dev.sophi.gateway.discord.OutgoingMessage
import io.kotest.core.spec.style.FunSpec
import io.kotest.matchers.nulls.shouldBeNull
import io.kotest.matchers.shouldBe
import io.kotest.matchers.string.shouldContain
import io.kotest.matchers.types.shouldBeInstanceOf
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.withTimeout
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import java.nio.file.Files
import java.nio.file.Path
import java.util.concurrent.TimeUnit

private fun j(s: String) = Json.parseToJsonElement(s).jsonObject
private fun dm(text: String, extra: String = "") =
    """{"envelope_id":"e1","type":"events_api","payload":{"event":{"type":"message","channel_type":"im","channel":"D1","user":"U42","text":"$text","ts":"1.1"$extra}}}"""

class SlackEnvelopesTest : FunSpec({
    test("both tokens, in either order; one alone is not enough") {
        slackTokens("xoxb-b  xapp-a") shouldBe SlackTokens("xapp-a", "xoxb-b")
        slackTokens("xapp-a").shouldBeNull()
        slackTokens(null).shouldBeNull()
    }

    test("a DM becomes a message; channels and SoPhi's own messages are ignored") {
        val d = (slackInbound(j(dm("hi")), "UBOT") as SlackIn.Event).dispatch
        d.data["channel_id"]!!.jsonPrimitive.content shouldBe "D1"
        d.data["author"]!!.jsonObject["id"]!!.jsonPrimitive.content shouldBe "U42"
        // ts is only unique within a channel; the gateway names inbox files after the id.
        d.data["id"]!!.jsonPrimitive.content shouldBe "D1-1.1"
        slackInbound(j(dm("hi").replace("\"im\"", "\"channel\"")), "UBOT").shouldBeNull()
        slackInbound(j(dm("hi").replace("U42", "UBOT")), "UBOT").shouldBeNull()
        slackInbound(j(dm("hi", ""","bot_id":"B1"""")), "UBOT").shouldBeNull()
        slackInbound(j(dm("hi", ""","subtype":"message_changed"""")), "UBOT").shouldBeNull()
    }

    test("a photo is fetched from its private url; a voice clip gets a plain answer") {
        val photo = (slackInbound(j(dm("menu", ""","subtype":"file_share","files":[{"mimetype":"image/png","size":5,"url_private_download":"https://files.slack.com/a.png"}]""")), "UBOT") as SlackIn.Event)
        photo.dispatch.data.toString() shouldContain "https://files.slack.com/a.png"
        photo.dispatch.data.toString() shouldContain "image/png"
        slackInbound(j(dm("", ""","subtype":"file_share","files":[{"mimetype":"audio/webm","size":5,"subtype":"slack_audio"}]""")), "UBOT") shouldBe
            SlackIn.Say("D1", voiceNotHeard("Slack"))
    }

    test("a button press in a DM is a click on the card as it stands") {
        val d = (slackInbound(j("""{"envelope_id":"e2","type":"interactive","payload":{"type":"block_actions","user":{"id":"U42"},
            "container":{"channel_id":"D1","message_ts":"9.9"},"channel":{"id":"D1"},"actions":[{"action_id":"p:k:allow","value":"p:k:allow"}],
            "message":{"text":"SoPhi asks a &lt; b","blocks":[{"type":"section"},{"type":"actions","elements":[{"type":"button","text":{"type":"plain_text","text":"Allow"},"action_id":"p:k:allow"}]}]}}}"""), "UBOT") as SlackIn.Event).dispatch
        d.type shouldBe "INTERACTION_CREATE"
        d.data["token"]!!.jsonPrimitive.content shouldBe "D1|9.9"
        d.data["data"]!!.jsonObject["custom_id"]!!.jsonPrimitive.content shouldBe "p:k:allow"
        d.data["message"].toString() shouldContain "Allow"
        d.data["message"]!!.jsonObject["content"]!!.jsonPrimitive.content shouldBe "SoPhi asks a < b"   // escaped again when sent
    }

    test("outgoing text is Slack mrkdwn, buttons are an actions block") {
        mrkdwn("**SoPhi asks** · a < b & c") shouldBe "*SoPhi asks* · a &lt; b &amp; c"
        val body = slackMessage("D1", OutgoingMessage("x", listOf(ActionRow(listOf(Button(3, "Allow", "p:k:allow"), Button(4, "Deny", "p:k:deny"))))))
        body.toString() shouldContain "\"action_id\":\"p:k:allow\""
        body.toString() shouldContain "\"style\":\"primary\""
        body.toString() shouldContain "\"style\":\"danger\""
        slackMessage("D1", OutgoingMessage("x"))["blocks"].toString() shouldBe "[]"
    }
})

class SlackClientTest : FunSpec({
    test("Socket Mode: acks, pairs, takes a DM and a photo, and answers a card through the gateway") {
        FakeWebSocket().use { ws ->
            ws.onOpen = { it.send("""{"type":"hello"}""") }
            FakeHttp { path, _ ->
                when {
                    path.endsWith("/auth.test") -> ok("""{"ok":true,"user_id":"UBOT","user":"sophi","team_id":"T1"}""")
                    path.endsWith("/apps.connections.open") -> ok("""{"ok":true,"url":"${ws.url}"}""")
                    path.endsWith("/chat.postMessage") -> ok("""{"ok":true,"ts":"5.5"}""")
                    path.endsWith("/files/a.png") -> 200 to "IMG".toByteArray()
                    else -> ok("""{"ok":true}""")
                }
            }.use { api ->
                val rig = GatewayRig({ SlackClient({ "xapp-A xoxb-B" }, it, api = api.base + "/api", filesBase = api.base + "/files/") },
                    { (it as SlackClient)::fetch })
                withTimeout(5_000) { rig.port.status.first { it is DiscordStatus.Connected } }
                ws.send(dm("123456"))
                ws.received.poll(5, TimeUnit.SECONDS) shouldBe """{"envelope_id":"e1"}"""
                eventually { rig.state.pairing != null }
                ws.send(dm("hello"))
                ws.send(dm("look", ""","subtype":"file_share","files":[{"mimetype":"image/png","size":3,"url_private_download":"${api.base}/files/a.png"}]"""))
                eventually { rig.host.received.size == 2 }
                (rig.host.received[0] as GatewayIn.Message).text shouldBe "hello"
                Files.readString(Path.of((rig.host.received[1] as GatewayIn.Message).photoPath!!)) shouldBe "IMG"
                api.calls.first { it.path.endsWith("/files/a.png") }.auth shouldBe "Bearer xoxb-B"
                api.calls.first { it.path.endsWith("/apps.connections.open") }.auth shouldBe "Bearer xapp-A"

                rig.host.result = { if (it is GatewayIn.AnswerPermission) GatewayResult.Answered(false) else GatewayResult.Sent("s1") }
                rig.host.out.emit(GatewayOut.Permission("k1", "s1", "Chat", "Run ls", canAnswer = true, tainted = false, createdAtMs = System.currentTimeMillis()))
                eventually { api.calls.any { it.path.endsWith("/chat.postMessage") && it.body.contains("p:k1:deny") } }
                ws.send("""{"envelope_id":"e3","type":"interactive","payload":{"type":"block_actions","user":{"id":"U42"},"container":{"channel_id":"D1","message_ts":"5.5"},
                    "channel":{"id":"D1"},"actions":[{"action_id":"p:k1:deny"}],"message":{"text":"SoPhi asks","blocks":[]}}}""")
                eventually { rig.host.received.size == 3 }
                (rig.host.received[2] as GatewayIn.AnswerPermission).allow shouldBe false
                eventually { api.calls.any { it.path.endsWith("/chat.update") && it.body.contains("Denied") && it.body.contains("\"ts\":\"5.5\"") } }
                rig.gateway.stop()
            }
        }
    }

    test("tokens Slack refuses stop with a reason") {
        FakeHttp { _, _ -> ok("""{"ok":false,"error":"invalid_auth"}""") }.use { api ->
            val c = SlackClient({ "xapp-A xoxb-B" }, CoroutineScope(SupervisorJob() + Dispatchers.IO), api = api.base)
            c.start()
            withTimeout(5_000) { c.status.first { it is DiscordStatus.Offline && it.reason != null } }
                .shouldBeInstanceOf<DiscordStatus.Offline>().reason shouldBe SLACK_BAD_TOKENS
            c.stop()
        }
    }

    test("one token alone says both are needed") {
        val c = SlackClient({ "xoxb-B" }, CoroutineScope(SupervisorJob() + Dispatchers.IO), api = "http://127.0.0.1:1")
        c.start()
        withTimeout(5_000) { c.status.first { it is DiscordStatus.Offline && it.reason != null } }
            .shouldBeInstanceOf<DiscordStatus.Offline>().reason shouldBe SLACK_NEEDS_BOTH
    }
})
