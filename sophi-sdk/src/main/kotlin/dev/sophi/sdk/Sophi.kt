package dev.sophi.sdk

public object Sophi {
    public fun runtime(block: RuntimeBuilder.() -> Unit): SophiRuntime =
        RuntimeBuilder().apply(block).build()
}
