package dev.sophi.cli

import io.kotest.core.spec.style.FunSpec
import io.kotest.matchers.shouldBe
import io.kotest.matchers.shouldNotBe
import java.time.Instant
import kotlin.io.path.createTempDirectory
import kotlin.io.path.exists
import kotlin.io.path.writeText

val RELEASES_JSON = """[
  {"tag_name":"voice-tools-3","draft":false,"prerelease":false},
  {"tag_name":"v1.7.0","draft":true,"prerelease":false},
  {"tag_name":"v1.6.1-rc1","draft":false,"prerelease":true},
  {"tag_name":"v1.6.0","draft":false,"prerelease":false},
  {"tag_name":"cli-v0.9.0","draft":false,"prerelease":false}]"""

class UpdateCheckTest : FunSpec({
    val dir = createTempDirectory("update-check")

    test("the newest published v* release, skipping drafts, prereleases and other tags") {
        latestRelease(RELEASES_JSON) shouldBe Release("v1.6.0", "1.6.0")
        latestRelease("""[{"tag_name":"cli-v1.2.3","draft":false,"prerelease":false}]""") shouldBe Release("cli-v1.2.3", "1.2.3")
    }

    test("a hotfix published after a newer release doesn't hide it: the highest version wins") {
        latestRelease("""[{"tag_name":"v1.4.1","draft":false,"prerelease":false},{"tag_name":"v1.5.0","draft":false,"prerelease":false}]""") shouldBe Release("v1.5.0", "1.5.0")
    }

    test("rate-limit JSON, HTML or nothing gives no release") {
        latestRelease("""{"message":"API rate limit exceeded"}""") shouldBe null
        latestRelease("<html>") shouldBe null
        latestRelease("") shouldBe null
    }

    test("versions compare by number, and only plain X.Y.Z") {
        isNewer("1.10.0", "1.9.3") shouldBe true
        isNewer("1.5.0", "1.5.0") shouldBe false
        isNewer("1.4.9", "1.5.0") shouldBe false
        isNewer("1.6.0", "dev") shouldBe false
        isNewer("1.6.0", "1.5.0-SNAPSHOT") shouldBe false
    }

    test("the notice comes from the cache; a stale cache is refreshed once a day") {
        var calls = 0
        var t = Instant.parse("2026-12-30T10:00:00Z")
        val c = UpdateCheck(dir.resolve("u.json"), fetch = { calls++; RELEASES_JSON }, now = { t })
        c.notice("1.5.0") shouldBe null
        calls shouldBe 0
        c.refreshIfStale(); calls shouldBe 1
        withDslPalette { dslLines(c.notice("1.5.0")!!) } shouldBe listOf("m:SoPhi 1.6.0 is out (you have 1.5.0) · sophi update")
        c.notice("1.6.0") shouldBe null
        t = t.plusSeconds(23 * 3600); c.refreshIfStale(); calls shouldBe 1
        t = t.plusSeconds(2 * 3600); c.refreshIfStale(); calls shouldBe 2
    }

    test("a broken cache, a failing fetch or a missing ~/.sophi never throws") {
        val f = dir.resolve("missing/dir/u.json")
        UpdateCheck(f, fetch = { RELEASES_JSON }).refreshIfStale()
        f.exists() shouldBe true
        f.writeText("{half")
        UpdateCheck(f, fetch = { null }).notice("1.5.0") shouldBe null
        UpdateCheck(f, fetch = { throw java.io.IOException("offline") }).refreshIfStale()
        UpdateCheck(f, fetch = { throw java.io.IOException("offline") }).fetchLatest() shouldBe null
        f.writeText("")
        UpdateCheck(f, fetch = { RELEASES_JSON }).refreshIfStale()
        UpdateCheck(f, fetch = { null }).notice("1.5.0") shouldNotBe null
    }

    test("a failed check counts as the day's check, and keeps the last answer") {
        var calls = 0
        var t = Instant.parse("2026-12-30T10:00:00Z")
        val f = dir.resolve("fail.json")
        UpdateCheck(f, fetch = { RELEASES_JSON }, now = { t }).refreshIfStale()
        t = t.plusSeconds(25 * 3600)
        val c = UpdateCheck(f, fetch = { calls++; null }, now = { t })
        c.refreshIfStale(); c.refreshIfStale()
        calls shouldBe 1
        c.notice("1.5.0") shouldNotBe null
    }

    test("only an interactive start of a released build checks") {
        shouldCheckForUpdates(true, "interactive", true, "1.5.0") shouldBe true
        shouldCheckForUpdates(false, "interactive", true, "1.5.0") shouldBe false
        shouldCheckForUpdates(true, "rpc", true, "1.5.0") shouldBe false
        shouldCheckForUpdates(true, "interactive", false, "1.5.0") shouldBe false
        shouldCheckForUpdates(true, "interactive", true, "dev") shouldBe false
        shouldCheckForUpdates(true, "interactive", true, "1.5.0-SNAPSHOT") shouldBe false
    }
})
