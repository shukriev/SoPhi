package dev.sophi.core.tools

import io.kotest.core.spec.style.FunSpec
import io.kotest.matchers.collections.shouldBeEmpty
import io.kotest.matchers.collections.shouldContainExactly
import io.kotest.matchers.shouldBe

class ToolRegistryHoldBackTest : FunSpec({

    fun tool(n: String) = object : Tool {
        override val name = n
        override val description = "d $n"
        override val parametersJson = "{}"
        override suspend fun execute(argumentsJson: String) = "ok"
    }

    fun registry(vararg names: String) = ToolRegistry().also { r -> names.forEach { r.register(tool(it)) } }

    test("holdBack hides a group's tools until activated, then appends them in the given order") {
        val r = registry("a", "b", "c")
        r.holdBack(listOf(ToolGroup("G", "g", listOf("c", "b"), listOf("gee"))))
        r.registerToolSearchIfDeferred()
        r.definitions().map { it.name } shouldBe listOf("a", "tool_search")
        r.definitions(listOf("c", "b", "c")).map { it.name } shouldBe listOf("a", "tool_search", "c", "b")
    }

    test("an unregistered name in a group is ignored") {
        val r = registry("a", "b")
        r.holdBack(listOf(ToolGroup("G", "g", listOf("b", "ghost"), listOf("gee"))))
        r.groups().single().tools shouldBe listOf("b")
        r.groupOf("ghost") shouldBe null
        r.isDeferred("b") shouldBe true
    }

    test("a keyword loads the whole group; a keyword inside a longer word does not") {
        val r = registry("read_file", "move_file", "other")
        r.holdBack(listOf(ToolGroup("Files", "files", listOf("read_file", "move_file"), listOf("file", "folder"))))
        r.loadedBy("tidy the files in Downloads") shouldContainExactly listOf("read_file", "move_file")
        r.loadedBy("update my profile").shouldBeEmpty()
    }
})
