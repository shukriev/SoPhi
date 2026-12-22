package dev.sophi.cli

import com.github.ajalt.clikt.core.CliktCommand
import dev.sophi.ai.api.LLMProvider
import dev.sophi.calendar.provider.CalendarProvider
import dev.sophi.calendar.tools.buildCalendarProvider
import dev.sophi.core.dryrun.ChangePlanStore
import dev.sophi.sdk.briefing
import dev.sophi.sdk.dayWindowEnd
import dev.sophi.sdk.briefingWindowStart
import dev.sophi.sdk.markBriefed
import kotlinx.coroutines.runBlocking
import java.nio.file.Path

/**
 * `sophi briefing`'s text for saved [settings]: since the last briefing (24h the first time), with a lede from
 * [model] (provider and model name) when it resolves; when it throws, the template alone. Then marks the user briefed.
 */
internal suspend fun runBriefing(
    settings: Map<String, String>, nowMs: Long, model: () -> Pair<LLMProvider, String>,
    calendar: () -> CalendarProvider = ::buildCalendarProvider,
    plans: ChangePlanStore = ChangePlanStore(),
): String {
    val dir = settings["schedule-dir"]?.let { Path.of(it) } ?: defaultScheduleDir()
    val m = runCatching(model).getOrNull()
    val events = runCatching { calendarDayEvents(calendar(), nowMs, dayWindowEnd(nowMs)) }.getOrDefault(emptyList())
    return briefing(dir, briefingWindowStart(dir, nowMs), nowMs, m?.first, m?.second, plans = plans, events = events).also { markBriefed(dir, nowMs) }
}

/** The session's configured model, local first (as `sophi doctor` resolves it); one try, no retries. */
internal fun configuredModel(settings: Map<String, String>): Pair<LLMProvider, String> {
    val r = resolveProvider(settings["provider"] ?: "local", settings["base-url"], settings["model"],
        settings["context-window-tokens"]?.toIntOrNull(), loadModelCatalog { })
    return buildProvider(r, null, settings["llm-timeout-seconds"]?.toLongOrNull() ?: 60, maxRetries = 0) to r.model
}

class BriefingCommand : CliktCommand(name = "briefing", help = "What scheduled tasks did since your last briefing (the last 24h the first time), and what is still ahead today") {
    override fun run() = runBlocking {
        val settings = CliSettingsStore { System.err.println(it) }.usable()
        echo(runBriefing(settings, System.currentTimeMillis(), { configuredModel(settings) }))
    }
}
