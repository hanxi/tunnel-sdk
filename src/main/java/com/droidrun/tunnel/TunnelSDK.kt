package com.droidrun.tunnel

import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.ServiceConnection
import android.os.Build
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import android.util.Log
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import java.util.concurrent.ConcurrentHashMap
import kotlin.coroutines.resume
import kotlin.coroutines.resumeWithException

/**
 * Public API for the Cloudflare Tunnel SDK.
 *
 * Provides a simple interface to start and manage cloudflared tunnels.
 */
object TunnelSDK {
    private const val TAG = "TunnelSDK"
    private const val START_TIMEOUT_MS = 60_000L

    private var service: TunnelService? = null
    private var bound = false
    private val bindMutex = Mutex()
    private val stateListeners = mutableSetOf<TunnelStateListener>()
    private val pendingUrlCallbacks = ConcurrentHashMap<Int, (String) -> Unit>()
    private val pendingErrorCallbacks = ConcurrentHashMap<Int, (String) -> Unit>()
    private var appContext: Context? = null

    // Internal coroutine scope for async operations
    private val sdkScope = CoroutineScope(Dispatchers.Main + Job())
    private val mainHandler = Handler(Looper.getMainLooper())

    private val connection = object : ServiceConnection {
        override fun onServiceConnected(name: ComponentName?, binder: IBinder?) {
            Log.d(TAG, "Service connected")
            val tunnelBinder = binder as TunnelService.TunnelBinder
            service = tunnelBinder.getService()
            bound = true
            
            // Set up listeners
            service?.stateListener = { port, state ->
                notifyStateChanged(port, state)
            }
            service?.urlListener = { port, url ->
                notifyUrlResolved(port, url)
                pendingUrlCallbacks.remove(port)?.invoke(url)
            }
            service?.errorListener = { port, error ->
                notifyError(port, error)
                pendingErrorCallbacks.remove(port)?.invoke(error)
            }
        }

        override fun onServiceDisconnected(name: ComponentName?) {
            Log.d(TAG, "Service disconnected")
            service?.stateListener = null
            service?.urlListener = null
            service?.errorListener = null
            service = null
            bound = false
        }
    }

    /**
     * Starts a tunnel for the specified port and waits for the URL to be resolved.
     * 
     * @param context Application context
     * @param port Local port to tunnel
     * @return The public tunnel URL
     * @throws TunnelException if the tunnel fails to start or times out
     */
    suspend fun start(context: Context, port: Int): String = withContext(Dispatchers.IO) {
        start(context, port, TunnelConfig(port))
    }

    /**
     * Starts a tunnel with the specified configuration and waits for the URL to be resolved.
     * 
     * @param context Application context
     * @param port Local port to tunnel
     * @param config Tunnel configuration
     * @return The public tunnel URL
     * @throws TunnelException if the tunnel fails to start or times out
     */
    suspend fun start(context: Context, port: Int, config: TunnelConfig): String = withContext(Dispatchers.IO) {
        val ctx = context.applicationContext
        appContext = ctx

        // Bind to service
        ensureServiceBound(ctx)

        val svc = service ?: throw TunnelException("Service not available")

        // Check if already running and has URL
        svc.getTunnelUrl(port)?.let { existingUrl ->
            Log.d(TAG, "Tunnel for port $port already running with URL: $existingUrl")
            return@withContext existingUrl
        }

        // Wait for URL with timeout
        val url = withTimeoutOrNull(START_TIMEOUT_MS) {
            suspendCancellableCoroutine<String> { continuation ->
                var resumed = false
                
                pendingUrlCallbacks[port] = { urlStr: String ->
                    if (!resumed) {
                        resumed = true
                        continuation.resumeWith(Result.success(urlStr))
                    }
                }
                
                pendingErrorCallbacks[port] = { error ->
                    if (!resumed) {
                        resumed = true
                        continuation.resumeWithException(TunnelException(error))
                    }
                }

                continuation.invokeOnCancellation {
                    pendingUrlCallbacks.remove(port)
                    pendingErrorCallbacks.remove(port)
                }

                // Start the tunnel
                try {
                    svc.startTunnel(config)
                } catch (e: Exception) {
                    if (!resumed) {
                        resumed = true
                        continuation.resumeWithException(TunnelException("Failed to start tunnel: ${e.message}", e))
                    }
                }
            }
        } ?: throw TunnelException("Tunnel start timed out after ${START_TIMEOUT_MS}ms")

        url
    }

    /**
     * Starts tunnels for multiple ports and waits for all URLs to be resolved.
     * 
     * @param context Application context
     * @param ports List of local ports to tunnel
     * @return Map of port to public tunnel URL
     * @throws TunnelException if any tunnel fails to start or times out
     */
    suspend fun startMultiple(context: Context, ports: List<Int>): Map<Int, String> = withContext(Dispatchers.IO) {
        val ctx = context.applicationContext
        appContext = ctx

        if (ports.isEmpty()) {
            return@withContext emptyMap()
        }

        // Bind to service
        ensureServiceBound(ctx)

        val svc = service ?: throw TunnelException("Service not available")
        val results = ConcurrentHashMap<Int, String>()
        val remainingPorts = ports.toMutableSet()

        // Check for already running tunnels
        ports.forEach { port ->
            svc.getTunnelUrl(port)?.let { url ->
                results[port] = url
                remainingPorts.remove(port)
            }
        }

        if (remainingPorts.isEmpty()) {
            return@withContext results.toMap()
        }

        // Wait for all URLs with timeout
        val success = withTimeoutOrNull(START_TIMEOUT_MS) {
            suspendCancellableCoroutine { continuation ->
                var resumed = false

                remainingPorts.forEach { port ->
                    pendingUrlCallbacks[port] = { url ->
                        results[port] = url
                        remainingPorts.remove(port)
                        if (remainingPorts.isEmpty() && !resumed) {
                            resumed = true
                            continuation.resume(true)
                        }
                    }

                    pendingErrorCallbacks[port] = { error ->
                        if (!resumed) {
                            resumed = true
                            continuation.resumeWithException(TunnelException("Port $port failed: $error"))
                        }
                    }
                }

                continuation.invokeOnCancellation {
                    remainingPorts.forEach { port ->
                        pendingUrlCallbacks.remove(port)
                        pendingErrorCallbacks.remove(port)
                    }
                }

                // Start all tunnels
                try {
                    remainingPorts.toList().forEach { port ->
                        svc.startTunnel(TunnelConfig(port))
                    }
                } catch (e: Exception) {
                    if (!resumed) {
                        resumed = true
                        continuation.resumeWithException(TunnelException("Failed to start tunnels: ${e.message}", e))
                    }
                }
            }
        }

        if (success == null) {
            throw TunnelException("Tunnel start timed out after ${START_TIMEOUT_MS}ms. " +
                    "Pending ports: $remainingPorts")
        }

        results.toMap()
    }

    /**
     * Stops all running tunnels.
     */
    fun stop(context: Context) {
        Log.d(TAG, "Stopping all tunnels")
        service?.stopAllTunnels()
        unbindAndStopService(context.applicationContext)
    }

    /**
     * Stops the tunnel for the specified port.
     */
    fun stop(context: Context, port: Int) {
        Log.d(TAG, "Stopping tunnel for port $port")
        service?.stopTunnel(port)
        
        // If no more tunnels running, stop the service
        if (service?.isAnyRunning() != true) {
            unbindAndStopService(context.applicationContext)
        }
    }

    /**
     * Starts tunnels for multiple ports asynchronously with callbacks.
     * This is a non-suspending alternative to [startMultiple] for Java/Android compatibility.
     *
     * @param context Application context
     * @param ports List of local ports to tunnel
     * @param onSuccess Callback with map of port to public tunnel URL
     * @param onError Callback with error message
     */
    fun startMultipleAsync(
        context: Context,
        ports: List<Int>,
        onSuccess: (Map<Int, String>) -> Unit,
        onError: (String) -> Unit
    ) {
        sdkScope.launch {
            try {
                val urls = startMultiple(context, ports)
                mainHandler.post { onSuccess(urls) }
            } catch (e: TunnelException) {
                mainHandler.post { onError(e.message ?: "Unknown error") }
            } catch (e: Exception) {
                mainHandler.post { onError(e.message ?: "Unknown error") }
            }
        }
    }

    /**
     * Releases SDK resources. Call when the SDK is no longer needed.
     */
    fun release() {
        sdkScope.cancel()
        service = null
        bound = false
        appContext = null
        stateListeners.clear()
        pendingUrlCallbacks.clear()
        pendingErrorCallbacks.clear()
    }

    /**
     * Checks if any tunnel is running.
     */
    fun isRunning(): Boolean = service?.isAnyRunning() == true

    /**
     * Checks if a tunnel is running for the specified port.
     */
    fun isRunning(port: Int): Boolean = service?.isRunning(port) == true

    /**
     * Gets the URL for a specific port.
     */
    fun getUrl(port: Int): String? = service?.getTunnelUrl(port)

    /**
     * Gets all tunnel URLs.
     */
    fun getUrls(): Map<Int, String> = service?.getAllUrls() ?: emptyMap()

    /**
     * Adds a state listener.
     */
    fun addStateListener(listener: TunnelStateListener) {
        synchronized(stateListeners) {
            stateListeners.add(listener)
        }
    }

    /**
     * Removes a state listener.
     */
    fun removeStateListener(listener: TunnelStateListener) {
        synchronized(stateListeners) {
            stateListeners.remove(listener)
        }
    }

    private suspend fun ensureServiceBound(context: Context) {
        bindMutex.withLock {
            if (bound && service != null) {
                return
            }

            Log.d(TAG, "Binding to TunnelService")
            
            val intent = Intent(context, TunnelService::class.java)
            
            // Start as foreground service
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                context.startForegroundService(intent)
            } else {
                context.startService(intent)
            }

            // Bind to service and wait
            suspendCancellableCoroutine { continuation ->
                val bindConnection = object : ServiceConnection {
                    override fun onServiceConnected(name: ComponentName?, binder: IBinder?) {
                        Log.d(TAG, "Service connected in bind")
                        val tunnelBinder = binder as TunnelService.TunnelBinder
                        service = tunnelBinder.getService()
                        bound = true
                        
                        // Set up listeners
                        service?.stateListener = { port, state ->
                            notifyStateChanged(port, state)
                        }
                        service?.urlListener = { port, url ->
                            notifyUrlResolved(port, url)
                            pendingUrlCallbacks.remove(port)?.invoke(url)
                        }
                        service?.errorListener = { port, error ->
                            notifyError(port, error)
                            pendingErrorCallbacks.remove(port)?.invoke(error)
                        }
                        
                        continuation.resume(Unit)
                    }

                    override fun onServiceDisconnected(name: ComponentName?) {
                        Log.d(TAG, "Service disconnected in bind")
                        service?.stateListener = null
                        service?.urlListener = null
                        service?.errorListener = null
                        service = null
                        bound = false
                    }
                }

                // Use the persistent connection
                val bindResult = context.bindService(intent, connection, Context.BIND_AUTO_CREATE)
                if (!bindResult) {
                    continuation.resumeWithException(TunnelException("Failed to bind to TunnelService"))
                    return@suspendCancellableCoroutine
                }
                
                // Also bind with our local connection for the callback
                context.bindService(intent, bindConnection, Context.BIND_AUTO_CREATE)

                continuation.invokeOnCancellation {
                    try {
                        context.unbindService(bindConnection)
                    } catch (e: Exception) {
                        // Ignore
                    }
                }
            }
        }
    }

    private fun unbindAndStopService(context: Context) {
        try {
            if (bound) {
                context.unbindService(connection)
                bound = false
            }
        } catch (e: Exception) {
            Log.e(TAG, "Error unbinding service", e)
        }
        
        try {
            context.stopService(Intent(context, TunnelService::class.java))
        } catch (e: Exception) {
            Log.e(TAG, "Error stopping service", e)
        }
        
        service = null
        appContext = null
    }

    private fun notifyStateChanged(port: Int, state: TunnelState) {
        synchronized(stateListeners) {
            stateListeners.toList()
        }.forEach { listener ->
            try {
                listener.onStateChanged(port, state)
            } catch (e: Exception) {
                Log.e(TAG, "Error notifying state listener", e)
            }
        }
    }

    private fun notifyUrlResolved(port: Int, url: String) {
        synchronized(stateListeners) {
            stateListeners.toList()
        }.forEach { listener ->
            try {
                listener.onUrlResolved(port, url)
            } catch (e: Exception) {
                Log.e(TAG, "Error notifying URL listener", e)
            }
        }
    }

    private fun notifyError(port: Int, error: String) {
        synchronized(stateListeners) {
            stateListeners.toList()
        }.forEach { listener ->
            try {
                listener.onError(port, error)
            } catch (e: Exception) {
                Log.e(TAG, "Error notifying error listener", e)
            }
        }
    }
}

/**
 * Listener interface for tunnel state changes.
 */
interface TunnelStateListener {
    /**
     * Called when the tunnel state changes.
     */
    fun onStateChanged(port: Int, state: TunnelState)

    /**
     * Called when the tunnel URL is resolved.
     */
    fun onUrlResolved(port: Int, url: String)

    /**
     * Called when an error occurs.
     */
    fun onError(port: Int, error: String)
}

/**
 * Exception thrown when tunnel operations fail.
 */
class TunnelException(
    message: String,
    cause: Throwable? = null
) : Exception(message, cause)
