package com.zerocode.app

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
import android.os.PowerManager
import androidx.core.app.NotificationCompat
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch

class ZeroCodeService : Service() {

    inner class LocalBinder : Binder() {
        fun getService(): ZeroCodeService = this@ZeroCodeService
    }

    private val binder = LocalBinder()
    private val serviceScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private var wakeLock: PowerManager.WakeLock? = null

    private val logLines = ArrayDeque<String>()
    private var logTotalChars = 0
    var logListener: (() -> Unit)? = null
    var statusListener: ((String, Boolean) -> Unit)? = null

    lateinit var runtime: LinuxRuntimeManager
        private set

    companion object {
        const val CHANNEL_ID = "zerocode_runtime_channel"
        const val NOTIF_ID = 1001
        const val ACTION_STOP = "com.zerocode.app.ACTION_STOP"
        const val ACTION_START_ALL = "com.zerocode.app.ACTION_START_ALL"
    }

    override fun onCreate() {
        super.onCreate()
        createNotificationChannel()
        acquireWakeLock()

        runtime = LinuxRuntimeManager(
            context = this,
            onLog = { line -> appendLog(line) },
            onStatus = { text, ok ->
                statusListener?.invoke(text, ok)
                updateNotification(text)
            },
        )
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        if (intent?.action == ACTION_STOP) {
            runtime.stopAll()
            stopForeground(STOP_FOREGROUND_REMOVE)
            stopSelf()
            return START_NOT_STICKY
        }

        startForeground(NOTIF_ID, buildNotification("ZeroCode запущен в фоне"))

        if (intent?.action == ACTION_START_ALL || !runtime.isServerRunning) {
            serviceScope.launch {
                runtime.extractBundledAssets()
                if (!runtime.isOpencodeRunning) {
                    runtime.startOpencode()
                }
                if (!runtime.isServerRunning) {
                    runtime.startZeroCodeServer()
                }
            }
        }

        return START_STICKY
    }

    override fun onBind(intent: Intent?): IBinder = binder

    override fun onDestroy() {
        runtime.stopAll()
        releaseWakeLock()
        serviceScope.cancel()
        super.onDestroy()
    }

    fun appendLog(line: String) {
        synchronized(logLines) {
            logLines.addLast(line)
            logTotalChars += line.length + 1
            while (logLines.size > 300 || logTotalChars > 24_000) {
                val removed = logLines.removeFirst()
                logTotalChars -= removed.length + 1
            }
        }
        logListener?.invoke()
    }

    fun getLogsSnapshot(): String {
        synchronized(logLines) {
            val sb = StringBuilder(logTotalChars.coerceAtLeast(16))
            for (l in logLines) {
                sb.append(l).append('\n')
            }
            return sb.toString()
        }
    }

    fun clearLogs() {
        synchronized(logLines) {
            logLines.clear()
            logTotalChars = 0
        }
        logListener?.invoke()
    }

    fun runSetupLinux() {
        serviceScope.launch { runtime.setupUbuntu() }
    }

    fun runInstallOpencode() {
        serviceScope.launch { runtime.installOpencode() }
    }

    fun runStartOpencode() {
        serviceScope.launch { runtime.startOpencode() }
    }

    fun runStartServer() {
        serviceScope.launch { runtime.startZeroCodeServer() }
    }

    fun runCustomCommand(cmd: String) {
        serviceScope.launch { runtime.runCommand(cmd) }
    }

    private fun acquireWakeLock() {
        val pm = getSystemService(Context.POWER_SERVICE) as PowerManager
        wakeLock = pm.newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "ZeroCode::RuntimeWakeLock").apply {
            setReferenceCounted(false)
            acquire()
        }
    }

    private fun releaseWakeLock() {
        try {
            wakeLock?.let { if (it.isHeld) it.release() }
        } catch (_: Exception) {
        }
        wakeLock = null
    }

    private fun createNotificationChannel() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            val channel = NotificationChannel(
                CHANNEL_ID,
                getString(R.string.notif_channel_name),
                NotificationManager.IMPORTANCE_LOW,
            ).apply {
                description = getString(R.string.notif_channel_desc)
            }
            val nm = getSystemService(NotificationManager::class.java)
            nm.createNotificationChannel(channel)
        }
    }

    private fun buildNotification(content: String): Notification {
        val openIntent = PendingIntent.getActivity(
            this,
            0,
            Intent(this, MainActivity::class.java),
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
        )
        val stopIntent = PendingIntent.getService(
            this,
            1,
            Intent(this, ZeroCodeService::class.java).apply { action = ACTION_STOP },
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
        )
        return NotificationCompat.Builder(this, CHANNEL_ID)
            .setSmallIcon(R.drawable.ic_terminal)
            .setContentTitle("ZeroCode")
            .setContentText(content)
            .setOngoing(true)
            .setContentIntent(openIntent)
            .addAction(R.drawable.ic_terminal, getString(R.string.action_stop), stopIntent)
            .build()
    }

    private fun updateNotification(content: String) {
        val nm = getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
        nm.notify(NOTIF_ID, buildNotification(content))
    }
}
