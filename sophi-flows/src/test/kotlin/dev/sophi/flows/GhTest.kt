package dev.sophi.flows

import io.kotest.core.spec.style.FunSpec
import io.kotest.matchers.shouldBe
import io.kotest.matchers.string.shouldContain

class GhTest : FunSpec({
    test("macOS: missing gh says brew") {
        ghAdvice("Mac OS X", GhStatus.MISSING)!! shouldContain "brew install gh"
    }
    test("Windows: missing gh says winget") {
        ghAdvice("Windows 11", GhStatus.MISSING)!! shouldContain "winget install --id GitHub.cli"
    }
    test("Linux (and ChromeOS): missing gh points at cli.github.com") {
        ghAdvice("Linux", GhStatus.MISSING)!!.let { it shouldContain "https://cli.github.com"; it shouldContain "gh auth login" }
    }
    test("logged out says gh auth login; ready says nothing") {
        ghAdvice("Linux", GhStatus.LOGGED_OUT)!! shouldContain "gh auth login"
        ghAdvice("Linux", GhStatus.READY) shouldBe null
    }
    test("ghStatus: no gh is MISSING, a non-zero exit LOGGED_OUT, zero READY") {
        ghStatus { null } shouldBe GhStatus.MISSING
        ghStatus { 1 } shouldBe GhStatus.LOGGED_OUT
        ghStatus { 0 } shouldBe GhStatus.READY
    }
})
