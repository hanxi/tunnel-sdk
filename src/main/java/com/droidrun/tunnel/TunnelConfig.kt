package com.droidrun.tunnel

data class TunnelConfig(
    val port: Int,
    val tag: String = "tunnel-$port",
    val maxRetries: Int = 3,
    val retryDelayMs: Long = 5000L
)
