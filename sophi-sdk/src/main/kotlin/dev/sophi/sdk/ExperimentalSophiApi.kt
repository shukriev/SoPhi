package dev.sophi.sdk

@RequiresOptIn(
    level = RequiresOptIn.Level.WARNING,
    message = "This SoPhi API is experimental: it works, but it may change in a minor release.",
)
@Retention(AnnotationRetention.BINARY)
public annotation class ExperimentalSophiApi
