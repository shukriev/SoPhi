package dev.sophi.cli

import dev.sophi.core.agent.AgentConfig
import dev.sophi.core.reports.ReportSource
import dev.sophi.core.reports.ReportStore
import dev.sophi.core.session.AgentSession
import dev.sophi.core.session.FileSessionManager
import io.kotest.core.spec.style.FunSpec
import io.kotest.engine.spec.tempdir
import io.kotest.matchers.shouldBe
import io.kotest.matchers.string.shouldContain
import kotlinx.coroutines.runBlocking
import java.time.LocalDate
import java.time.ZoneId

class SlashReportsTest : FunSpec({
    fun dsl(role: Role, text: String) = "\uE000${role.name.lowercase()}\uE001$text\uE002"
    fun String.unpaint() = replace(Regex("\uE000[a-z]+\uE001|\uE002"), "")
    fun at(day: String) = LocalDate.parse(day).atTime(12, 0).atZone(ZoneId.systemDefault()).toInstant().toEpochMilli()
    fun store() = ReportStore(tempdir().toPath()).also {
        it.save("Zebra migration", "research", "Zebras migrate [1].", listOf(ReportSource(1, "https://z.example/a", null)), null, "m", nowMs = at("2026-12-16"))
        it.save("Heron census", "research", "Herons nest in reeds.", emptyList(), null, "m", verified = false, nowMs = at("2026-12-17"))
    }
    fun handler(out: MutableList<String>, reports: ReportStore? = null, day: (suspend () -> String)? = null) =
        SlashHandler(FileSessionManager(tempdir().toPath()), null, AgentConfig(model = "m"), reports = reports, day = day) { out += it }
    fun run(h: SlashHandler, line: String) = runBlocking { h.handle(line, AgentSession(id = "s")) }

    test("/reports lists, /reports words searches, /reports with no store says so") {
        val out = mutableListOf<String>()
        val h = handler(out, store())
        run(h, "/reports")
        out.size shouldBe 2
        out[0] shouldContain "Heron census"
        out.clear()
        run(h, "/reports zebra")
        out.size shouldBe 1
        out[0] shouldContain "Zebra migration"
        out.clear()
        run(handler(out), "/reports")
        out shouldBe listOf("Reports aren't available.")
    }

    test("/reports rows are painted but read the same as the plain line") {
        val s = store()
        val out = mutableListOf<String>()
        withDslPalette { run(handler(out, s), "/reports") }
        out.size shouldBe 2
        out[0] shouldContain dsl(Role.F, "2026-12-17")
        val plain = s.list().map(::reportLine)
        out.map { it.unpaint() } shouldBe plain
    }

    test("paintReportLine stripped of paint is reportLine, for one source, many and unverified") {
        val s = store()
        val one = s.list().last()
        val none = s.list().first()
        withDslPalette {
            for (r in listOf(one, none)) paintReportLine(r).unpaint() shouldBe reportLine(r)
        }
        reportLine(one) shouldContain "(1 source)"
        reportLine(none) shouldContain "unverified"
    }

    test("/day prints the day runner's text, painted; no model turn") {
        val out = mutableListOf<String>()
        run(handler(out, day = { "Tuesday 22 Dec, 08:12 to midnight\n\nNeeds you (1)\n  - x" }), "/day")
        out.joinToString("\n") shouldBe "Tuesday 22 Dec, 08:12 to midnight\n\nNeeds you (1)\n  - x"
        out.clear()
        withDslPalette { run(handler(out, day = { "Thursday 17 Dec, 08:12 to midnight\n\nNeeds you (1)\n  - x\n\nPromises (1)\n  - y" }), "/day") }
        out shouldBe listOf(dsl(Role.P, "Thursday 17 Dec, 08:12 to midnight"), "", dsl(Role.P, "Needs you (1)"), dsl(Role.NY, "  - x"), "",
            dsl(Role.P, "Promises (1)"), dsl(Role.T, "  - y"))
        out.clear()
        run(handler(out), "/day")
        out shouldBe listOf("My day isn't available.")
    }

    test("/research with no question prints the usage") {
        val out = mutableListOf<String>()
        run(handler(out), "/research")
        out shouldBe listOf("Usage: /research <question>")
    }

    test("/help lists the three new commands") {
        val out = mutableListOf<String>()
        run(handler(out), "/help")
        val help = out.joinToString("\n")
        help shouldContain "/research <question>"
        help shouldContain "/reports [words]"
        help shouldContain "/day"
    }
})
