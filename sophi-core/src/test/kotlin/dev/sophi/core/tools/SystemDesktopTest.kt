package dev.sophi.core.tools

import io.kotest.core.spec.style.FunSpec
import io.kotest.matchers.shouldBe
import kotlinx.coroutines.runBlocking

class SystemDesktopTest : FunSpec({
    fun opened(os: String): Pair<SystemDesktop, List<String>> {
        var seen = emptyList<String>()
        val d = SystemDesktop(os) { cmd, _ -> seen = cmd; 0 to "" }
        runBlocking { d.open("http://127.0.0.1:1/a/x?t=y") }
        return d to seen
    }

    test("macOS opens with open") {
        opened("Mac OS X").let { (d, cmd) ->
            cmd shouldBe listOf("open", "http://127.0.0.1:1/a/x?t=y")
            d.canOpen shouldBe true
        }
    }

    test("Linux opens with xdg-open") {
        opened("Linux").second shouldBe listOf("xdg-open", "http://127.0.0.1:1/a/x?t=y")
    }

    test("Windows opens through the URL protocol handler") {
        opened("Windows 11").let { (d, cmd) ->
            cmd shouldBe listOf("rundll32", "url.dll,FileProtocolHandler", "http://127.0.0.1:1/a/x?t=y")
            d.canOpen shouldBe true
        }
    }
})
