package dev.sophi.cli

import com.github.ajalt.mordant.rendering.AnsiLevel
import com.github.ajalt.mordant.rendering.TextColors
import com.github.ajalt.mordant.rendering.TextStyle
import com.github.ajalt.mordant.rendering.TextStyles
import com.github.ajalt.mordant.terminal.TerminalInfo

enum class Role { T, M, F, P, OK, TOOL, CODE, RULE, NY, BAR, WARN, DEL, ADD, RM, HUNK, KEY, KEYON }

/** How a role is painted. One instance per run, picked from the terminal's colour level. */
class Palette(val level: Level) {
    enum class Level { TRUECOLOR, ANSI256, ANSI16, NONE, DSL }

    fun paint(role: Role, text: String): String = when (level) {
        Level.DSL -> "\uE000${role.name.lowercase()}\uE001$text\uE002"
        Level.NONE -> when (role) {
            Role.KEY, Role.KEYON, Role.WARN -> "[${text.trim()}]"
            Role.RULE -> text.replace('─', '-')
            else -> text
        }
        else -> if (role == Role.T) text else style(role)(text)
    }

    private fun style(role: Role): TextStyle {
        val lvl = if (level == Level.TRUECOLOR) AnsiLevel.TRUECOLOR else AnsiLevel.ANSI256
        fun fg(hex: String) = TextColors.rgb(hex, lvl)
        // tinted backgrounds only at truecolor
        fun on(fgHex: String, bgHex: String, bold: Boolean = false): TextStyle {
            val s = if (level == Level.TRUECOLOR) fg(fgHex) on TextColors.rgb(bgHex).bg else fg(fgHex)
            return if (bold) s + TextStyles.bold else s
        }
        if (level == Level.ANSI16) {
            val s: TextStyle = when (role) {
                Role.M, Role.F, Role.RULE -> TextColors.gray
                Role.P -> TextColors.magenta + TextStyles.bold
                Role.OK, Role.ADD -> TextColors.green
                Role.TOOL -> TextStyle(bold = true)
                Role.CODE -> TextColors.cyan
                Role.NY -> TextColors.brightMagenta + TextStyles.bold
                Role.BAR -> TextColors.brightMagenta
                Role.WARN -> TextColors.yellow + TextStyles.bold
                Role.DEL, Role.RM -> TextColors.red
                Role.HUNK -> TextColors.blue
                Role.KEY -> TextStyle(inverse = true)
                Role.KEYON -> TextStyle(inverse = true, bold = true)
                Role.T -> TextStyle()
            }
            return s
        }
        val s: TextStyle = run {
            when (role) {
                Role.M -> fg("#a49fc3")
                Role.F -> fg("#8a85b0")
                Role.P -> fg("#c9a0e8") + TextStyles.bold
                Role.OK -> fg("#7ee0b5")
                Role.TOOL -> fg("#e8d4f8")
                Role.CODE -> on("#e8d4f8", "#2a234a")
                Role.RULE -> fg("#443864")
                Role.NY -> fg("#f7b8d0") + TextStyles.bold
                Role.BAR -> fg("#f0a0c0")
                Role.WARN -> on("#f5c26b", "#3a2f3a", bold = true)
                Role.DEL -> fg("#ff9d9d")
                Role.ADD -> on("#7ee0b5", "#1b243d")
                Role.RM -> on("#ff9d9d", "#281b39")
                Role.HUNK -> fg("#7c95ff")
                Role.KEY -> if (level == Level.TRUECOLOR) on("#e8d4f8", "#3b3b8f", bold = true) else TextStyle(inverse = true)
                Role.KEYON -> if (level == Level.TRUECOLOR) on("#14144a", "#c9a0e8", bold = true) else TextStyle(inverse = true, bold = true)
                Role.T -> TextStyle()
            }
        }
        return s
    }

    companion object {
        fun detect(info: TerminalInfo, env: (String) -> String? = System::getenv): Palette {
            if (!env("NO_COLOR").isNullOrEmpty() || !info.outputInteractive) return Palette(Level.NONE)
            return Palette(
                when (info.ansiLevel) {
                    AnsiLevel.TRUECOLOR -> Level.TRUECOLOR
                    AnsiLevel.ANSI256 -> Level.ANSI256
                    AnsiLevel.ANSI16 -> Level.ANSI16
                    AnsiLevel.NONE -> Level.NONE
                },
            )
        }
    }
}

// ponytail: one process-wide palette, set once in SophiCli before the REPL starts; pass it through constructors if a second terminal ever exists
@Volatile var palette: Palette = Palette(Palette.Level.NONE)

fun paint(role: Role, text: String): String = palette.paint(role, text)
