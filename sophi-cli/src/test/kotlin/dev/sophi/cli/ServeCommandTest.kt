package dev.sophi.cli

import io.kotest.core.spec.style.FunSpec
import io.kotest.matchers.shouldBe
import io.kotest.matchers.string.shouldContain
import io.kotest.matchers.string.shouldNotContain
import java.nio.file.Path

class ServeCommandTest : FunSpec({
    test("serve --openai --port parses; host defaults to this computer only") {
        val cmd = ServeCommand().apply { parse(listOf("--openai", "--port", "9000")) }
        cmd.openai shouldBe true
        cmd.port shouldBe 9000
        cmd.host shouldBe "127.0.0.1"
    }

    test("the banner gives the base URL and where the token is, never the token") {
        val text = serveBanner("http://127.0.0.1:8484/v1", Path.of("/home/ana/.sophi/openai-token"), listOf("sophi", "reader"), "127.0.0.1")
        text shouldContain "http://127.0.0.1:8484/v1"
        text shouldContain "/home/ana/.sophi/openai-token"
        text shouldContain "sophi, reader"
        text shouldNotContain "other computers"
    }

    test("binding beyond loopback says so") {
        serveBanner("http://0.0.0.0:8484/v1", Path.of("t"), listOf("sophi"), "0.0.0.0") shouldContain "other computers"
    }
})
