package com.droidrun.tunnel

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.os.Binder
import android.os.Build
import android.os.IBinder
import android.util.Log
import androidx.core.app.NotificationCompat
import java.io.File

/**
 * Android ForegroundService that manages multiple cloudflared tunnels.
 */
class TunnelService : Service() {
    companion object {
        private const val TAG = "TunnelService"
        const val NOTIFICATION_CHANNEL_ID = "tunnel_service_channel"
        const val NOTIFICATION_ID = 3001
        const val ACTION_STOP = "com.droidrun.tunnel.STOP"
    }

    inner class TunnelBinder : Binder() {
        fun getService(): TunnelService = this@TunnelService
    }

    private val binder = TunnelBinder()
    private val tunnelManagers = mutableMapOf<Int, TunnelProcessManager>() // port -> manager
    private val tunnelUrls = mutableMapOf<Int, String>() // port -> url
    private var binaryPath: File? = null

    // Listeners for state and URL changes
    internal var stateListener: ((Int, TunnelState) -> Unit)? = null
    internal var urlListener: ((Int, String) -> Unit)? = null
    internal var errorListener: ((Int, String) -> Unit)? = null

    override fun onCreate() {
        super.onCreate()
        Log.d(TAG, "TunnelService created")
        createNotificationChannel()
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        Log.d(TAG, "TunnelService onStartCommand, action: ${intent?.action}")
        
        when (intent?.action) {
            ACTION_STOP -> {
                Log.d(TAG, "Stop action received")
                stopAllTunnels()
                stopSelf()
                return START_NOT_STICKY
            }
        }

        startForeground(NOTIFICATION_ID, createNotification())
        return START_STICKY
    }

    override fun onBind(intent: Intent?): IBinder {
        Log.d(TAG, "TunnelService onBind")
        return binder
    }

    override fun onDestroy() {
        Log.d(TAG, "TunnelService onDestroy")
        stopAllTunnels()
        super.onDestroy()
    }

    private fun createNotificationChannel() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            val channel = NotificationChannel(
                NOTIFICATION_CHANNEL_ID,
                "Cloudflare Tunnel",
                NotificationManager.IMPORTANCE_LOW
            ).apply {
                description = "Notification channel for Cloudflare Tunnel service"
                setShowBadge(false)
            }

            val notificationManager = getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
            notificationManager.createNotificationChannel(channel)
        }
    }

    private fun createNotification(): Notification {
        val stopIntent = Intent(this, TunnelService::class.java).apply {
            action = ACTION_STOP
        }
        val stopPendingIntent = PendingIntent.getService(
            this,
            0,
            stopIntent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )

        val activeTunnels = tunnelManagers.count { it.value.isRunning() }
        val contentText = if (activeTunnels > 0) {
            "Tunnels are active ($activeTunnels running)"
        } else if (tunnelManagers.isNotEmpty()) {
            "Starting tunnels..."
        } else {
            "Tunnel service running"
        }

        return NotificationCompat.Builder(this, NOTIFICATION_CHANNEL_ID)
            .setContentTitle("Cloudflare Tunnel")
            .setContentText(contentText)
            .setSmallIcon(android.R.drawable.ic_menu_share)
            .setOngoing(true)
            .setPriority(NotificationCompat.PRIORITY_LOW)
            .addAction(
                android.R.drawable.ic_menu_close_clear_cancel,
                "Stop",
                stopPendingIntent
            )
            .build()
    }

    private fun updateNotification() {
        val notificationManager = getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
        notificationManager.notify(NOTIFICATION_ID, createNotification())
    }

    /**
     * Starts a tunnel for the specified configuration.
     * 
     * @param config Tunnel configuration
     * @throws TunnelInstallException if the binary cannot be found or made executable
     */
    @Synchronized
    fun startTunnel(config: TunnelConfig) {
        Log.d(TAG, "Starting tunnel for port ${config.port}")

        // Ensure binary is installed
        if (binaryPath == null) {
            binaryPath = TunnelInstaller.ensureBinary(applicationContext)
        }

        // Check if tunnel already exists for this port
        if (tunnelManagers.containsKey(config.port)) {
            Log.w(TAG, "Tunnel already exists for port ${config.port}")
            val existingManager = tunnelManagers[config.port]!!
            if (existingManager.isRunning()) {
                existingManager.tunnelUrl?.let { url ->
                    urlListener?.invoke(config.port, url)
                }
                return
            }
            // Stop existing non-running tunnel before creating new one
            existingManager.stop()
        }

        // Create new process manager
        val manager = TunnelProcessManager(config)
        
        manager.stateListener = { state ->
            Log.d(TAG, "Tunnel ${config.port} state changed: $state")
            stateListener?.invoke(config.port, state)
            
            if (state == TunnelState.ERROR) {
                errorListener?.invoke(config.port, "Tunnel failed after max retries")
            }
            
            updateNotification()
        }

        manager.urlListener = { url ->
            Log.d(TAG, "Tunnel ${config.port} URL resolved: $url")
            synchronized(tunnelUrls) {
                tunnelUrls[config.port] = url
            }
            urlListener?.invoke(config.port, url)
            updateNotification()
        }

        tunnelManagers[config.port] = manager
        manager.start(binaryPath!!)
    }

    /**
     * Stops the tunnel for the specified port.
     */
    @Synchronized
    fun stopTunnel(port: Int) {
        Log.d(TAG, "Stopping tunnel for port $port")
        tunnelManagers[port]?.stop()
        tunnelManagers.remove(port)
        synchronized(tunnelUrls) {
            tunnelUrls.remove(port)
        }
        updateNotification()
    }

    /**
     * Stops all running tunnels.
     */
    @Synchronized
    fun stopAllTunnels() {
        Log.d(TAG, "Stopping all tunnels")
        tunnelManagers.values.forEach { it.stop() }
        tunnelManagers.clear()
        synchronized(tunnelUrls) {
            tunnelUrls.clear()
        }
        updateNotification()
    }

    /**
     * Gets the tunnel URL for the specified port.
     */
    fun getTunnelUrl(port: Int): String? {
        synchronized(tunnelUrls) {
            return tunnelUrls[port]
        }
    }

    /**
     * Gets all tunnel URLs.
     */
    fun getAllUrls(): Map<Int, String> {
        synchronized(tunnelUrls) {
            return tunnelUrls.toMap()
        }
    }

    /**
     * Checks if a tunnel is running for the specified port.
     */
    fun isRunning(port: Int): Boolean {
        return tunnelManagers[port]?.isRunning() == true
    }

    /**
     * Checks if any tunnel is running.
     */
    fun isAnyRunning(): Boolean {
        return tunnelManagers.any { it.value.isRunning() }
    }

    /**
     * Gets recent logs for a specific tunnel.
     */
    fun getRecentLogs(port: Int): List<String> {
        return tunnelManagers[port]?.getRecentLogs() ?: emptyList()
    }
}
