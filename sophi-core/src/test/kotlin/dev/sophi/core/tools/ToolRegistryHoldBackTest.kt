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

    test("a subset with tool_search keeps the groups: group tools stay hidden until activated") {
        val r = registry("a", "b", "c")
        r.holdBack(listOf(ToolGroup("G", "g", listOf("b", "c"), listOf("gee"))))
        r.registerToolSearchIfDeferred()
        val sub = r.subset(listOf("a", "b", "tool_search"))
        sub.definitions().map { it.name } shouldBe listOf("a", "tool_search")
        sub.definitions(listOf("b", "c")).map { it.name } shouldBe listOf("a", "tool_search", "b")
        sub.groups().single().tools shouldBe listOf("b")
    }

    test("a subset without tool_search shows everything it has") {
        val r = registry("a", "b")
        r.holdBack(listOf(ToolGroup("G", "g", listOf("b"), listOf("gee"))))
        r.registerToolSearchIfDeferred()
        r.subset(listOf("a", "b")).definitions().map { it.name } shouldBe listOf("a", "b")
    }

    test("a group tool's loadsOn regex loads it") {
        val t = object : Tool {
            override val name = "g1"
            override val description = "d"
            override val parametersJson = "{}"
            override val loadsOn = Regex("zebra")
            override suspend fun execute(argumentsJson: String) = "ok"
        }
        val r = ToolRegistry().register(t)
        r.holdBack(listOf(ToolGroup("G", "g", listOf("g1"), listOf("gee"))))
        r.loadedBy("a zebra walks") shouldBe listOf("g1")
    }
})
