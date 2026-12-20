package dev.sophi.schedule.model

import kotlinx.serialization.Serializable

@Serializable
sealed class Trigger {
    @Serializable
    data class Interval(val everySeconds: Long) : Trigger()

    @Serializable
    data class Once(val atMs: Long) : Trigger()

    @Serializable
    data class Cron(val expression: String) : Trigger()

    @Serializable
    object Manual : Trigger()

    /** Started by a signed POST to `/hooks/<pathToken>` (WebhookServer); never due on a clock. */
    @Serializable
    data class Webhook(val pathToken: String = newWebhookToken()) : Trigger()
}

/** 128 random bits as hex: a webhook task's secret path. */
fun newWebhookToken(): String =
    ByteArray(16).also { java.security.SecureRandom().nextBytes(it) }.joinToString("") { "%02x".format(it) }
