package dev.sophi.cli

import io.kotest.core.spec.style.FunSpec
import io.kotest.matchers.collections.shouldBeEmpty
import java.io.File

class ConsoleGoldenTest : FunSpec({
    test("no golden contains an emoji") {
        val bad = File("src/test/resources/console").listFiles { f -> f.extension == "dsl" }.orEmpty().flatMap { f ->
            f.readText().codePoints().toArray()
                .filter { (it in 0x1F300..0x1FAFF || it in 0x2600..0x27BF) && it != 0x2713 && it != 0x2717 }
                .map { "${f.name}: U+%04X".format(it) }
        }
        bad.shouldBeEmpty()
    }
})
