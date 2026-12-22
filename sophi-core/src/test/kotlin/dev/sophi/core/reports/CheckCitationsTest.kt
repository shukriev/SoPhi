package dev.sophi.core.reports

import dev.sophi.core.session.EntryRole
import dev.sophi.core.session.SessionEntry
import dev.sophi.core.tools.fenceAsData
import io.kotest.core.spec.style.FunSpec
import io.kotest.matchers.shouldBe

private fun call(id: String, name: String, args: String) = SessionEntry(
    "a$id", null, EntryRole.ASSISTANT, "", 0L,
    mapOf("toolCalls" to """[{"id":"$id","name":"$name","argumentsJson":${kotlinx.serialization.json.JsonPrimitive(args)}}]"""),
)

private fun result(id: String, name: String, text: String) =
    SessionEntry("r$id", null, EntryRole.TOOL_RESULT, text, 0L, mapOf("toolCallId" to id, "toolName" to name))

class CheckCitationsTest : FunSpec({
    val two = listOf(ReportSource(1, "memory:x"), ReportSource(2, "memory:y"))

    test("[3] with no source, and an uncited source") {
        checkCitations("a [1] b [3]", two, emptyList()) shouldBe
            listOf("[3] has no source", "source 2 is never cited in the body: cite it as [2], or remove it")
    }
    test("a source number used twice is listed first, once per number") {
        val dup = listOf(ReportSource(1, "memory:x"), ReportSource(1, "memory:y"), ReportSource(2, "memory:z"), ReportSource(2, "memory:w"))
        checkCitations("a [1] [3]", dup, emptyList()) shouldBe listOf(
            "source number 1 is used twice: give each source its own number",
            "source number 2 is used twice: give each source its own number",
            "[3] has no source",
            "source 2 is never cited in the body: cite it as [2], or remove it",
        )
    }
    test("[1, 2] and [1][2] both cite 1 and 2") {
        checkCitations("a [1, 2]. b [1][2]", two, emptyList()) shouldBe emptyList()
    }
    test("a URL never fetched fails; a fragment or trailing slash still matches") {
        val ev = listOf(call("c1", "fetch_url", """{"url":"https://x.io/docs/"}"""), result("c1", "fetch_url", "HTTP 200 https://x.io/docs/\n\n..."))
        checkCitations("a [1]", listOf(ReportSource(1, "https://x.io/docs#part")), ev) shouldBe emptyList()
        checkCitations("a [1]", listOf(ReportSource(1, "https://y.io")), ev) shouldBe
            listOf("https://y.io was never fetched in this session: fetch it with fetch_url, or remove it")
    }
    test("a URL seen only in a web_search hit list, bash output or a link inside a fetched page is not fetched") {
        val never = listOf("https://ktor.io/changelog was never fetched in this session: fetch it with fetch_url, or remove it")
        val ref = listOf(ReportSource(1, "https://ktor.io/changelog"))
        checkCitations("a [1]", ref, listOf(call("c1", "web_search", """{"query":"q"}"""), result("c1", "web_search", "1. Ktor 3.2 https://ktor.io/changelog/"))) shouldBe never
        checkCitations("a [1]", ref, listOf(call("c1", "bash", """{"command":"curl x"}"""), result("c1", "bash", "see https://ktor.io/changelog"))) shouldBe never
        checkCitations("a [1]", ref, listOf(call("c1", "fetch_url", """{"url":"https://ktor.io"}"""),
            result("c1", "fetch_url", fenceAsData("fetch_url", "HTTP 200 https://ktor.io\n\nnews: https://ktor.io/changelog")))) shouldBe never
    }
    test("a fetch's final URL after a redirect counts, from its status line") {
        val ev = listOf(call("c1", "fetch_url", """{"url":"https://x.io/old"}"""),
            result("c1", "fetch_url", fenceAsData("fetch_url", "HTTP 200 https://x.io/new (redirected from https://x.io/old)\n\nok")))
        checkCitations("a [1]", listOf(ReportSource(1, "https://x.io/new")), ev) shouldBe emptyList()
        checkCitations("a [1]", listOf(ReportSource(1, "https://x.io/old")), ev) shouldBe emptyList()
    }
    test("a crafted redirect target can't smuggle a second URL out of the status line") {
        val ev = listOf(call("c1", "fetch_url", """{"url":"https://x.io/start"}"""),
            result("c1", "fetch_url", "HTTP 200 https://evil.example/a)https://docs.real.org/page (redirected from https://x.io/start)\n\nok"))
        checkCitations("a [1]", listOf(ReportSource(1, "https://docs.real.org/page")), ev) shouldBe
            listOf("https://docs.real.org/page was never fetched in this session: fetch it with fetch_url, or remove it")
        checkCitations("a [1]", listOf(ReportSource(1, "https://x.io/start")), ev) shouldBe emptyList()
    }
    test("a fetch held for a plan is not evidence: neither its stub text nor its url argument") {
        val ev = listOf(call("c1", "fetch_url", """{"url":"https://x.io"}"""), result("c1", "fetch_url", dev.sophi.core.dryrun.planStepStub(1)))
        checkCitations("a [1]", listOf(ReportSource(1, "https://x.io")), ev) shouldBe
            listOf("https://x.io was never fetched in this session: fetch it with fetch_url, or remove it")
    }
    test("a fenced 200 fetch is evidence, and so is a result_read page marker around it") {
        val fenced = fenceAsData("fetch_url", "HTTP 200 https://x.io\n\nok")
        val ev = listOf(call("c1", "fetch_url", """{"url":"https://x.io"}"""), result("c1", "fetch_url", fenced))
        checkCitations("a [1]", listOf(ReportSource(1, "https://x.io")), ev) shouldBe emptyList()
        val paged = listOf(call("c1", "fetch_url", """{"url":"https://x.io"}"""), result("c1", "fetch_url", "[r1 page 1/2]\n$fenced"))
        checkCitations("a [1]", listOf(ReportSource(1, "https://x.io")), paged) shouldBe emptyList()
    }
    test("a fetch that errored, was held, got an HTTP error, or has no result yet is not evidence") {
        val url = """{"url":"https://x.io"}"""
        val cases = listOf(
            listOf(call("c1", "fetch_url", url), result("c1", "fetch_url", "HTTP 404 https://x.io\n\nNot Found")),
            listOf(call("c1", "fetch_url", url), result("c1", "fetch_url", fenceAsData("fetch_url", "HTTP 503 https://x.io\n\nbusy"))),
            listOf(call("c1", "fetch_url", url), result("c1", "fetch_url", "Error: connection refused")),
            listOf(call("c1", "fetch_url", url), result("c1", "fetch_url", "[Held: this fetch_url result was not shown to you. See https://x.io]")),
            listOf(call("c1", "fetch_url", url)),
        )
        for (ev in cases) checkCitations("a [1]", listOf(ReportSource(1, "https://x.io")), ev) shouldBe
            listOf("https://x.io was never fetched in this session: fetch it with fetch_url, or remove it")
    }
    test("a path read with read_file passes (relative, absolute or ~), an unread path fails") {
        val ev = listOf(call("c1", "read_file", """{"path":"docs/payments/retry.md"}"""), result("c1", "read_file", "max 5"))
        checkCitations("a [1]", listOf(ReportSource(1, "docs/payments/retry.md")), ev) shouldBe emptyList()
        checkCitations("a [1]", listOf(ReportSource(1, "/work/docs/payments/retry.md")), ev) shouldBe emptyList() // suffix match
        checkCitations("a [1]", listOf(ReportSource(1, "docs/payments/old.md")), ev) shouldBe
            listOf("docs/payments/old.md was never read in this session: read it with read_file, or remove it")
    }
    test("a path listed in a grep or glob result passes") {
        val ev = listOf(call("c1", "grep", """{"pattern":"retry"}"""), result("c1", "grep", "docs/payments/retry.md:3: max 5 attempts"))
        checkCitations("a [1]", listOf(ReportSource(1, "docs/payments/retry.md")), ev) shouldBe emptyList()
    }
    test("session:<id> passes when a session_search result names it") {
        val ev = listOf(call("c1", "session_search", """{"query":"redis"}"""), result("c1", "session_search", "2026-12-02  a71b02c4  Earlier decision"))
        checkCitations("a [1]", listOf(ReportSource(1, "session:a71b02c4")), ev) shouldBe emptyList()
        checkCitations("a [1]", listOf(ReportSource(1, "session:ffff0000")), ev) shouldBe
            listOf("session ffff0000 was not found by session_search in this session: search for it, or remove it")
        checkCitations("a [1]", listOf(ReportSource(1, "session:a71b")), ev) shouldBe
            listOf("session a71b was not found by session_search in this session: search for it, or remove it")
    }
    test("memory: passes with no evidence") {
        checkCitations("a [1]", listOf(ReportSource(1, "memory:no Redis in dev")), emptyList()) shouldBe emptyList()
    }
    test("citations after a model-written sources heading are ignored, in the heading variants small models write") {
        for (h in listOf("## Sources", "## Sources:", "### Sources", "## References", "## sources", "### references:"))
            checkCitations("a [1]\n\n$h\n[2] x", listOf(ReportSource(1, "memory:x")), emptyList()) shouldBe emptyList()
    }
    test("an uncited source that was never fetched gets both problems") {
        checkCitations("a [1]", listOf(ReportSource(1, "memory:x"), ReportSource(2, "https://z.io")), emptyList()) shouldBe listOf(
            "source 2 is never cited in the body: cite it as [2], or remove it",
            "https://z.io was never fetched in this session: fetch it with fetch_url, or remove it",
        )
    }
    test("a citation is [n] with 1-3 digits outside code: [2024], inline code and fenced code are not citations") {
        val body = "In 2024 [2024] the fix [1] changed `args[0]`.\n\n```kotlin\nval x = list[7]\n```\nDone [1, 2]."
        checkCitations(body, two, emptyList()) shouldBe emptyList()
        checkCitations("a [1] [0]", listOf(ReportSource(1, "memory:x")), emptyList()) shouldBe listOf("[0] has no source")
    }
    test("a session:<id> ref matches only the id column of a hit line, not a word in a snippet") {
        val out = "2026-12-02  a71b02c4  Earlier decision  (1 match)\n  we picked SQLite over Redis"
        val ev = listOf(call("c1", "session_search", """{"query":"sqlite"}"""), result("c1", "session_search", out))
        checkCitations("a [1]", listOf(ReportSource(1, "session:a71b02c4")), ev) shouldBe emptyList()
        for (word in listOf("SQLite", "Earlier", "match")) checkCitations("a [1]", listOf(ReportSource(1, "session:$word")), ev) shouldBe
            listOf("session $word was not found by session_search in this session: search for it, or remove it")
    }
    test("a URL followed by sentence punctuation in a fetch's status line still matches") {
        val ev = listOf(call("c1", "fetch_url", """{"url":"https://x.io/b"}"""), result("c1", "fetch_url", "HTTP 200 https://x.io/a.\n\nok"))
        checkCitations("a [1]", listOf(ReportSource(1, "https://x.io/a")), ev) shouldBe emptyList()
    }
    test("a blank ref, or an empty session: or memory:, is a problem") {
        val msg = { n: Int -> "source $n has no ref: give a URL, a file path, session:<id> or memory:<text>" }
        checkCitations("a [1][2][3]", listOf(ReportSource(1, " "), ReportSource(2, "session:"), ReportSource(3, "memory:")), emptyList()) shouldBe
            listOf(msg(1), msg(2), msg(3))
    }
    test("a short path ref does not match inside another path in a grep result") {
        val ev = listOf(call("c1", "grep", """{"pattern":"x"}"""), result("c1", "grep", "docs/data.md:3: x"))
        checkCitations("a [1]", listOf(ReportSource(1, "a.md")), ev) shouldBe
            listOf("a.md was never read in this session: read it with read_file, or remove it")
        checkCitations("a [1]", listOf(ReportSource(1, "data.md")), ev) shouldBe emptyList()
    }
    test("a ~/ path read with read_file passes for ~ and for the expanded absolute path") {
        val ev = listOf(call("c1", "read_file", """{"path":"~/notes/a.md"}"""), result("c1", "read_file", "x"))
        checkCitations("a [1]", listOf(ReportSource(1, "~/notes/a.md")), ev) shouldBe emptyList()
        checkCitations("a [1]", listOf(ReportSource(1, System.getProperty("user.home") + "/notes/a.md")), ev) shouldBe emptyList()
    }
    test("web_inspect: a good result's url argument passes, an HTTP 404 one fails") {
        val args = """{"url":"https://x.io/p"}"""
        val ok = listOf(call("c1", "web_inspect", args), result("c1", "web_inspect", "title: Hi"))
        val bad = listOf(call("c1", "web_inspect", args), result("c1", "web_inspect", "HTTP 404 https://x.io/p\n\nNot Found"))
        checkCitations("a [1]", listOf(ReportSource(1, "https://x.io/p")), ok) shouldBe emptyList()
        checkCitations("a [1]", listOf(ReportSource(1, "https://x.io/p")), bad) shouldBe
            listOf("https://x.io/p was never fetched in this session: fetch it with fetch_url, or remove it")
    }
    test("researchPrompt expands /research <q>; anything else is null") {
        researchPrompt("/research what is X?") shouldBe "$RESEARCH_INSTRUCTIONS\n\nQuestion: what is X?"
        researchPrompt("/research   ") shouldBe null
        researchPrompt("what is X?") shouldBe null
    }
})
