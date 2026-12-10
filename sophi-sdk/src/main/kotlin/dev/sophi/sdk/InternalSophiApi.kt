package dev.sophi.sdk

@RequiresOptIn(
    level = RequiresOptIn.Level.ERROR,
    message = "This is SoPhi's own host glue, not for use outside SoPhi. It has no compatibility promise.",
)
@Retention(AnnotationRetention.BINARY)
public annotation class InternalSophiApi
