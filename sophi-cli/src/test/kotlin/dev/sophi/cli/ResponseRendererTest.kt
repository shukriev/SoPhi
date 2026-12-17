package dev.sophi.cli

import com.github.ajalt.mordant.rendering.TextStyles
import io.kotest.core.spec.style.FunSpec
import io.kotest.matchers.shouldBe

class ResponseRendererTest : FunSpec({
    test("renderText() leaves plain text unchanged") {
        ResponseRenderer.renderText("just plain text") shouldBe "just plain text"
    }

    test("renderText() bolds **marked** spans") {
        ResponseRenderer.renderText("this is **important**") shouldBe
            "this is ${TextStyles.bold("important")}"
    }

    test("renderText() dims each line inside a fenced code block") {
        val raw = "before\n```\nline one\nline two\n```\nafter"
        val expected = "before\n" +
            "│ line one\n" +
            "│ line two\n" +
            "after"
        ResponseRenderer.renderText(raw) shouldBe expected
    }
})
