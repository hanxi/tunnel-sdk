package com.droidrun.tunnel

import java.io.BufferedReader
import java.io.InputStream
import java.io.InputStreamReader
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.concurrent.thread

/**
 * Parses cloudflared process output to extract the tunnel URL.
 * 
 * cloudflared log format example:
 * ```
 * INF +------------------------------------------------------------+
 * INF |  https://abc.trycloudflare.com                             |
 * INF +------------------------------------------------------------+
 * ```
 */
class TunnelLogParser(
    private val inputStream: InputStream,
    private val onUrlParsed: (String) -> Unit,
    private val onLogLine: ((String) -> Unit)? = null
) {
    companion object {
        private const val RING_BUFFER_SIZE = 200
        private val URL_PATTERN = Regex("https://(?!api\\.)[a-z0-9-]+\\.trycloudflare\\.com")
    }

    private val running = AtomicBoolean(false)
    private val logBuffer = RingBuffer<String>(RING_BUFFER_SIZE)
    private var parserThread: Thread? = null
    private var urlFound = false

    /**
     * Starts the log parser in a background thread.
     */
    fun start() {
        if (running.getAndSet(true)) {
            return // Already running
        }

        parserThread = thread(name = "TunnelLogParser") {
            try {
                BufferedReader(InputStreamReader(inputStream)).use { reader ->
                    var line: String? = null
                    while (running.get() && reader.readLine().also { line = it } != null) {
                        val logLine = line ?: continue
                        
                        // Add to ring buffer
                        synchronized(logBuffer) {
                            logBuffer.add(logLine)
                        }
                        
                        // Notify log listener
                        onLogLine?.invoke(logLine)
                        
                        // Try to parse URL if not found yet
                        if (!urlFound) {
                            URL_PATTERN.find(logLine)?.let { matchResult ->
                                urlFound = true
                                onUrlParsed(matchResult.value)
                            }
                        }
                    }
                }
            } catch (e: Exception) {
                // Stream closed or interrupted, stop parsing
            } finally {
                running.set(false)
            }
        }
    }

    /**
     * Stops the log parser.
     */
    fun stop() {
        running.set(false)
        parserThread?.interrupt()
        parserThread = null
    }

    /**
     * Returns the most recent log lines (up to 200).
     */
    fun getRecentLogs(): List<String> {
        synchronized(logBuffer) {
            return logBuffer.toList()
        }
    }

    /**
     * A simple ring buffer implementation for storing recent log lines.
     */
    private class RingBuffer<T>(private val capacity: Int) {
        private val buffer = arrayOfNulls<Any>(capacity)
        private var head = 0
        private var size = 0

        fun add(element: T) {
            buffer[head] = element
            head = (head + 1) % capacity
            if (size < capacity) {
                size++
            }
        }

        @Suppress("UNCHECKED_CAST")
        fun toList(): List<T> {
            if (size == 0) return emptyList()
            
            val result = ArrayList<T>(size)
            val start = if (size < capacity) 0 else head
            for (i in 0 until size) {
                val index = (start + i) % capacity
                result.add(buffer[index] as T)
            }
            return result
        }
    }
}
