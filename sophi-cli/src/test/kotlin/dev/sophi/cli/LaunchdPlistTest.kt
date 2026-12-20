package dev.sophi.cli

import com.github.ajalt.clikt.core.UsageError
import io.kotest.assertions.throwables.shouldThrow
import io.kotest.core.spec.style.FunSpec
import io.kotest.matchers.shouldBe
import io.kotest.matchers.string.shouldContain
import java.nio.file.Path

class LaunchdPlistTest : FunSpec({
    val work = Path.of("/Users/me/work")
    val logs = Path.of("/Users/me/.sophi/schedule/logs")

    test("has WorkingDirectory, StandardOutPath and StandardErrorPath on one log, PATH and the absolute binary") {
        val xml = LaunchdPlist.build("/usr/local/bin/sophi", 60, work, logs, "/usr/bin:/bin")
        xml shouldContain "<string>/usr/local/bin/sophi</string>"
        xml shouldContain "<string>run-due</string>"
        xml shouldContain "<integer>60</integer>"
        xml shouldContain "<key>WorkingDirectory</key>\n    <string>/Users/me/work</string>"
        xml shouldContain "<key>StandardOutPath</key>\n    <string>/Users/me/.sophi/schedule/logs/scheduler.log</string>"
        xml shouldContain "<key>StandardErrorPath</key>\n    <string>/Users/me/.sophi/schedule/logs/scheduler.log</string>"
        xml shouldContain "<key>PATH</key>\n        <string>/usr/bin:/bin</string>"
    }

    test("values are XML-escaped") {
        val xml = LaunchdPlist.build("/a&b/sophi", 60, Path.of("/w/it's <a> & b"), logs, "/x&y")
        xml shouldContain "<string>/a&amp;b/sophi</string>"
        xml shouldContain "<string>/w/it's &lt;a&gt; &amp; b</string>"
        xml shouldContain "<string>/x&amp;y</string>"
    }

    test("a relative --sophi-bin is refused") {
        shouldThrow<UsageError> { launcherPath("bin/sophi") { null } }.message shouldContain "pass --sophi-bin /absolute/path"
        shouldThrow<UsageError> { launcherPath(null) { null } }
        shouldThrow<UsageError> { launcherPath(null) { "sophi" } }
    }

    test("SOPHI_LAUNCHER is the default, the option wins") {
        launcherPath(null) { if (it == "SOPHI_LAUNCHER") "/home/me/.local/bin/sophi" else null } shouldBe "/home/me/.local/bin/sophi"
        launcherPath("/opt/sophi") { "/home/me/.local/bin/sophi" } shouldBe "/opt/sophi"
    }

    test("cronLine matches the spec's shape and quotes a path with &, a space and a quote") {
        cronLine("/bin/sophi", Path.of("/w"), "/usr/bin", Path.of("/l/scheduler.log")) shouldBe
            "* * * * * cd '/w' && PATH='/usr/bin' '/bin/sophi' schedule run-due >> '/l/scheduler.log' 2>&1"
        cronLine("/b/sophi", Path.of("/w/bob's & co"), "/p", Path.of("/l")) shouldContain "cd '/w/bob'\\''s & co' &&"
    }

    test("the missing-launcher error says how to find the path") {
        shouldThrow<UsageError> { launcherPath(null) { null } }.message shouldContain "command -v sophi"
    }

    test("cronLine refuses a % or a newline in any value, naming it") {
        val ok = Path.of("/w")
        for (bad in listOf("a%b", "a\nb", "a\rb")) {
            shouldThrow<UsageError> { cronLine("/b/s", Path.of("/w/$bad"), "/p", Path.of("/l")) }.message shouldContain "/w/a"
            shouldThrow<UsageError> { cronLine("/b/$bad", ok, "/p", Path.of("/l")) }
            shouldThrow<UsageError> { cronLine("/b/s", ok, "/p:$bad", Path.of("/l")) }
            shouldThrow<UsageError> { cronLine("/b/s", ok, "/p", Path.of("/l/$bad")) }
        }
    }

    test("the plist refuses control characters other than tab") {
        shouldThrow<UsageError> { LaunchdPlist.build("/b/s", 60, work, logs, "/p\u0001") }
        shouldThrow<UsageError> { LaunchdPlist.build("/b/s", 60, Path.of("/w/a\u001bb"), logs, "/p") }
        LaunchdPlist.build("/b/s", 60, work, logs, "/p\t/q") shouldContain "/p\t/q"
    }

    test("an explicit --workdir must be an existing absolute folder") {
        shouldThrow<UsageError> { installWorkdir("relative/dir") }.message shouldContain "--workdir"
        shouldThrow<UsageError> { installWorkdir("/nonexistent/zzz") }
        val d = java.nio.file.Files.createTempDirectory("wd")
        installWorkdir(d.toString()) shouldBe d
    }
})
