package dev.sophi.core.tools

import io.kotest.core.spec.style.FunSpec
import io.kotest.matchers.shouldBe

class ToolWordsTest : FunSpec({
    test("searchWords keeps the content words, drops stop words, and stems them") {
        searchWords("Please make me a chart of the planets") shouldBe setOf("make", "chart", "planet")
        searchWords("watching prices") shouldBe setOf("watch", "price")
        searchWords("my profile") shouldBe setOf("profile")
        searchWords("files, folders & zip!") shouldBe setOf("file", "folder", "zip")
    }

    test("stem strips suffixes only when at least three letters remain") {
        stem("boxes") shouldBe "box"
        stem("bus") shouldBe "bus"
        stem("used") shouldBe "used"
    }
})
