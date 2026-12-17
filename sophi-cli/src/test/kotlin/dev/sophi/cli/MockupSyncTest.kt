package dev.sophi.cli

import io.kotest.core.spec.style.FunSpec
import io.kotest.matchers.shouldBe
import java.io.File
import java.nio.file.Path
import kotlin.io.path.isDirectory

private val mockupDir = System.getProperty("console.mockup.dir") ?: System.getenv("SOPHI_CONSOLE_MOCKUP_DIR")

// ponytail: regex over single-quoted literals only, no JS expressions in marked arrays; parse JS if artboards ever need them
private val ARRAY = Regex("""/\*\s*golden:([a-z0-9-]+)\s*\*/\s*const\s+\w+\s*=\s*\[(.*?)];[ \t]*(?:\r?\n|$)""", RegexOption.DOT_MATCHES_ALL)
private val STRING = Regex("""'((?:[^'\\]|\\.)*)'""")

class MockupSyncTest : FunSpec({
    test("every marked artboard array equals its golden").config(
        enabledIf = { mockupDir != null && Path.of(mockupDir).isDirectory() },
    ) {
        File(mockupDir).listFiles { f -> f.name.endsWith(".dc.html") }.orEmpty().sortedBy { it.name }.forEach { f ->
            ARRAY.findAll(f.readText()).forEach { m ->
                val name = m.groupValues[1]
                val golden = File("src/test/resources/console/$name.dsl")
                check(golden.exists()) { "${f.name}: marked array '$name' has no golden console/$name.dsl" }
                val lines = STRING.findAll(m.groupValues[2]).map { it.groupValues[1].replace(Regex("""\\(.)"""), "$1") }.toList()
                lines shouldBe golden.readText().removeSuffix("\n").split("\n")
            }
        }
    }
})
