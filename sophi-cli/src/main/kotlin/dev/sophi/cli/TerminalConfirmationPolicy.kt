package dev.sophi.cli

import com.github.ajalt.mordant.terminal.Terminal
import dev.sophi.core.audit.noteDecision
import dev.sophi.core.permissions.PermissionRules
import dev.sophi.core.tools.ConfirmationPolicy
import dev.sophi.core.tools.ConfirmationRequest

class TerminalConfirmationPolicy(
    private val terminal: Terminal,
    private val input: InputSource,
    private val rules: PermissionRules? = null,
    private val statusBar: StatusBar? = null,
) : ConfirmationPolicy {
    override suspend fun confirm(requests: List<ConfirmationRequest>): Map<String, Boolean> {
        if (requests.isEmpty()) return emptyMap()
        val single = requests.size == 1
        val offerRules = rules != null && requests.all { it.alwaysAllow != null }
        val toWrite = if (offerRules) requests.flatMap { it.alwaysAllow.orEmpty() } else emptyList()
        val ruleList = toWrite.distinct().joinToString(", ") { "${it.tool} ${it.pattern ?: "(any call)"}" }
        val answers = buildList {
            add(ConfirmAnswer.YES)
            if (offerRules) { add(ConfirmAnswer.SESSION); if (single) add(ConfirmAnswer.ALWAYS) }
            if (!single && requests.any { it.preview != null }) add(ConfirmAnswer.SHOW_ALL)
            add(ConfirmAnswer.NO)
        }
        val options = answers.mapIndexed { i, a ->
            val key = 'A' + i
            when (a) {
                ConfirmAnswer.YES -> Option(key, if (single) "Allow once" else "Allow all")
                ConfirmAnswer.SESSION -> Option(key, if (single) "Allow for this session" else "Allow these for this session", "allows " + ruleList + " until sophi exits")
                ConfirmAnswer.ALWAYS -> Option(key, "Always allow", "saves $ruleList to .sophi/permissions.json")
                ConfirmAnswer.SHOW_ALL -> Option(key, "Show every diff")
                ConfirmAnswer.NO -> Option(key, "Deny")
            }
        }
        val last = options.last().key
        val hint = (if (options.size == 2) "Press A or $last" else "Press A to $last") + " · Enter or Esc denies"
        val title = if (single) "SoPhi needs your approval to:" else "SoPhi wants to run ${requests.size} actions this round:"
        val body = if (single) singleBody(requests.single()) else batchBody(requests)
        return statusBar.asking(if (single) "permission" else "${requests.size} actions") {
            var decided: Map<String, Boolean>? = null
            while (decided == null) {
                terminal.println(needsYou(title, body, options, hint, width = consoleWidth(terminal.info.width)))
                val answer = input.awaitConfirmation(answers)
                if (answer == ConfirmAnswer.SHOW_ALL) {
                    requests.forEach { r ->
                        terminal.println(paint(Role.TOOL, r.toolName))
                        approvalBody(r).forEach(terminal::println)
                    }
                    continue
                }
                try {
                    if (answer == ConfirmAnswer.SESSION) rules!!.addSessionAllows(toWrite)
                    if (answer == ConfirmAnswer.ALWAYS) rules!!.addProjectAllows(toWrite)
                } catch (e: Exception) {
                    terminal.println(paint(Role.DEL, "Could not save the rule: ${e.message}"))
                }
                val allow = answer in setOf(ConfirmAnswer.YES, ConfirmAnswer.SESSION, ConfirmAnswer.ALWAYS)
                requests.forEach { noteDecision(it.callId, "user") }
                decided = requests.associate { it.callId to allow }
            }
            decided
        }
    }

    private fun approvalBody(r: ConfirmationRequest): List<String> = r.preview?.let(::diffLines) ?: approvalLines(r.argumentsJson)

    private fun singleBody(r: ConfirmationRequest): List<String> =
        listOf(paint(Role.TOOL, r.toolName) + (riskTag(r.riskLevel)?.let { "  $it" } ?: "")) + approvalBody(r)

    // edit_file/write_file have no confirmationPreview, so their rows show no +/- counts (the artboard's `new · +40` isn't produced).
    private fun batchBody(requests: List<ConfirmationRequest>): List<String> {
        val nameWidth = requests.maxOf { it.toolName.length }
        val rows = requests.map { r ->
            val lines = r.preview?.lines().orEmpty()
            val add = lines.count { it.startsWith("+") && !it.startsWith("+++") }
            val rm = lines.count { it.startsWith("-") && !it.startsWith("---") }
            paint(Role.TOOL, r.toolName.padEnd(nameWidth)) + "  " + paint(Role.M, argSummary(r.argumentsJson)) +
                (if (add + rm > 0) "  " + paint(Role.ADD, "+$add") + " " + paint(Role.RM, "-$rm") else "") +
                (riskTag(r.riskLevel)?.let { "  $it" } ?: "")
        }
        val first = requests.firstNotNullOfOrNull { it.preview }?.lines().orEmpty()
        val hunk = first.indexOfFirst { it.startsWith("@@") }.let { s ->
            if (s < 0) first.take(12) else first.drop(s).let { t -> t.take(1) + t.drop(1).takeWhile { !it.startsWith("@@") } }
        }
        return if (hunk.isEmpty()) rows else rows + "" + diffLines(hunk.joinToString("\n"))
    }
}
