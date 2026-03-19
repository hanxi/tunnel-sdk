package com.droidrun.tunnel

import android.util.Log
import java.io.File
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import kotlin.concurrent.thread

/**
 * Manages a single cloudflared tunnel process for a specific port.
 */
class TunnelProcessManager(
    val config: TunnelConfig
) {
    companion object {
        private const val TAG = "TunnelProcessManager"
    }

    @Volatile
    var state: TunnelState = TunnelState.IDLE
        private set(value) {
            field = value
            stateListener?.invoke(value)
        }

    @Volatile
    var tunnelUrl: String? = null
        private set

    var stateListener: ((TunnelState) -> Unit)? = null
    var urlListener: ((String) -> Unit)? = null

    private var process: Process? = null
    private var logParser: TunnelLogParser? = null
    private var monitorThread: Thread? = null
    
    private val isRunning = AtomicBoolean(false)
    private val retryCount = AtomicInteger(0)
    private val shouldRestart = AtomicBoolean(true)

    /**
     * Starts the cloudflared tunnel process.
     * 
     * @param binaryPath Path to the cloudflared binary
     */
    @Synchronized
    fun start(binaryPath: File) {
        if (isRunning.get()) {
            Log.w(TAG, "[${config.tag}] Tunnel already running")
            return
        }

        shouldRestart.set(true)
        retryCount.set(0)
        startProcess(binaryPath)
    }

    private fun startProcess(binaryPath: File) {
        state = TunnelState.STARTING
        isRunning.set(true)

        try {
            Log.d(TAG, "[${config.tag}] Starting cloudflared tunnel for port ${config.port}")

            val command = listOf(
                binaryPath.absolutePath,
                "tunnel",
                "--url", "http://127.0.0.1:${config.port}",
                "--no-autoupdate"
            )

            val processBuilder = ProcessBuilder(command)
                .redirectErrorStream(true)

            process = processBuilder.start()

            // Start log parser
            logParser = TunnelLogParser(
                inputStream = process!!.inputStream,
                onUrlParsed = { url ->
                    Log.d(TAG, "[${config.tag}] Tunnel URL resolved: $url")
                    tunnelUrl = url
                    state = TunnelState.RUNNING
                    retryCount.set(0) // Reset retry count on successful connection
                    urlListener?.invoke(url)
                },
                onLogLine = { line ->
                    Log.v(TAG, "[${config.tag}] $line")
                }
            )
            logParser?.start()

            // Start monitor thread
            monitorThread = thread(name = "TunnelMonitor-${config.tag}") {
                try {
                    val exitCode = process?.waitFor() ?: -1
                    Log.d(TAG, "[${config.tag}] Process exited with code: $exitCode")
                    
                    handleProcessExit(exitCode, binaryPath)
                } catch (e: InterruptedException) {
                    Log.d(TAG, "[${config.tag}] Monitor thread interrupted")
                }
            }

        } catch (e: Exception) {
            Log.e(TAG, "[${config.tag}] Failed to start tunnel", e)
            state = TunnelState.ERROR
            isRunning.set(false)
        }
    }

    private fun handleProcessExit(exitCode: Int, binaryPath: File) {
        logParser?.stop()
        logParser = null
        isRunning.set(false)

        if (!shouldRestart.get()) {
            // Intentional stop
            state = TunnelState.STOPPED
            return
        }

        // Process crashed, attempt restart
        val currentRetry = retryCount.incrementAndGet()
        if (currentRetry <= config.maxRetries) {
            Log.w(TAG, "[${config.tag}] Tunnel crashed (exit code: $exitCode), " +
                    "retry $currentRetry/${config.maxRetries} in ${config.retryDelayMs}ms")
            
            state = TunnelState.STARTING
            
            thread(name = "TunnelRetry-${config.tag}") {
                try {
                    Thread.sleep(config.retryDelayMs)
                    if (shouldRestart.get()) {
                        startProcess(binaryPath)
                    }
                } catch (e: InterruptedException) {
                    Log.d(TAG, "[${config.tag}] Retry thread interrupted")
                }
            }
        } else {
            Log.e(TAG, "[${config.tag}] Max retries exceeded, giving up")
            state = TunnelState.ERROR
        }
    }

    /**
     * Stops the cloudflared tunnel process.
     */
    @Synchronized
    fun stop() {
        if (!isRunning.get() && state == TunnelState.STOPPED) {
            return
        }

        Log.d(TAG, "[${config.tag}] Stopping tunnel")
        state = TunnelState.STOPPING
        shouldRestart.set(false)

        // Stop log parser
        logParser?.stop()
        logParser = null

        // Destroy process
        try {
            process?.destroy()
            process?.waitFor()
        } catch (e: Exception) {
            Log.e(TAG, "[${config.tag}] Error stopping process", e)
        }
        process = null

        // Interrupt monitor thread
        monitorThread?.interrupt()
        monitorThread = null

        tunnelUrl = null
        isRunning.set(false)
        state = TunnelState.STOPPED
        Log.d(TAG, "[${config.tag}] Tunnel stopped")
    }

    /**
     * Returns recent log lines from the tunnel process.
     */
    fun getRecentLogs(): List<String> {
        return logParser?.getRecentLogs() ?: emptyList()
    }

    /**
     * Checks if the tunnel is currently running.
     */
    fun isRunning(): Boolean = isRunning.get() && state == TunnelState.RUNNING
}
