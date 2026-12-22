package dev.sophi.cli

import com.github.ajalt.clikt.core.CliktCommand
import com.github.ajalt.clikt.parameters.arguments.argument
import com.github.ajalt.clikt.parameters.options.default
import com.github.ajalt.clikt.parameters.options.option
import com.github.ajalt.clikt.parameters.types.int
import dev.sophi.schedule.engine.DEFAULT_WEBHOOK_PORT
import dev.sophi.schedule.engine.GITHUB_SIGNATURE_HEADER
import dev.sophi.schedule.engine.SOPHI_SIGNATURE_HEADER
import dev.sophi.schedule.engine.WEBHOOK_PATH_PREFIX
import dev.sophi.schedule.engine.WebhookRateLimit
import dev.sophi.schedule.engine.WebhookSecrets
import dev.sophi.schedule.engine.WebhookServer
import dev.sophi.schedule.model.Trigger
import dev.sophi.schedule.store.TaskStore
import java.net.BindException
import java.net.InetAddress
import java.nio.file.Path

internal fun webhookSecrets(home: Path) = WebhookSecrets(home.resolve("webhooks"))

/** `sophi schedule webhook-url <task>`: where to POST and how to sign; the secret stays in its file. */
class ScheduleWebhookUrl(
    private val home: Path, private val ref: String, private val host: String, private val port: Int,
    private val echo: (String) -> Unit,
) {
    fun run() {
        val task = TaskStore(home.resolve("tasks.json")).list().let { all -> all.find { it.id == ref } ?: all.find { it.name == ref } }
            ?: return echo("No task found with id or name $ref")
        val trigger = task.trigger as? Trigger.Webhook
            ?: return echo("Task ${task.id} (${task.name}) isn't started by a webhook. Set trigger_type webhook to make it one.")
        val secrets = webhookSecrets(home)
        secrets.secretFor(task.id)
        echo("URL:    http://$host:$port$WEBHOOK_PATH_PREFIX${trigger.pathToken}  (POST; served by `sophi schedule daemon`)")
        echo("Secret: ${secrets.path(task.id)}")
        echo("Sign the raw body with HMAC-SHA256 and send it as $GITHUB_SIGNATURE_HEADER: sha256=<hex> (GitHub does this)")
        echo("or $SOPHI_SIGNATURE_HEADER: sha256=<hex> from any other sender. Unsigned calls are refused.")
        echo("It listens on this computer only; a sender on the internet needs a tunnel you set up.")
    }
}

/** The daemon's listener, or null after saying why when it can't start (a busy port must not stop the schedule). */
internal fun startWebhookListener(
    home: Path, host: String, port: Int, maxPerHour: Int, log: (String) -> Unit, launch: (String, String) -> Unit,
): WebhookServer? = try {
    if (!InetAddress.getByName(host).isLoopbackAddress) log("Webhooks listen on $host: other computers on the network can reach them.")
    WebhookServer(TaskStore(home.resolve("tasks.json")), webhookSecrets(home), WebhookRateLimit(maxPerHour),
        host = host, port = port, log = log, launch = launch).also { it.start() }
} catch (e: BindException) {
    log("Webhooks are off: $host:$port is in use (${e.message}). Pick another with --webhook-port.")
    null
} catch (e: java.io.IOException) {
    log("Webhooks are off: can't listen on $host:$port (${e.message}).")
    null
}

class ScheduleWebhookUrlCommand : CliktCommand(name = "webhook-url", help = "Print a webhook task's URL and where its signing secret is") {
    private val scheduleDirStr: String by option("--schedule-dir").default(defaultScheduleDir().toString())
    private val host: String by option("--webhook-host").default("127.0.0.1")
    private val port: Int by option("--webhook-port").int().default(DEFAULT_WEBHOOK_PORT)
    private val task by argument(help = "task id or name")
    override fun run() = ScheduleWebhookUrl(Path.of(scheduleDirStr), task, host, port) { echo(it) }.run()
}
