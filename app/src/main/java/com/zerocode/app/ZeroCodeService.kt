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
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import java.io.File

class ZeroCodeService : Service() {

    inner class LocalBinder : Binder() {
        fun getService(): ZeroCodeService = this@ZeroCodeService
    }

    private val binder = LocalBinder()
    private val serviceScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private var wakeLock: PowerManager.WakeLock? = null

    private val logLines = ArrayDeque<String>()
    private var logTotalChars = 0

    @Volatile
    var isBootstrapping: Boolean = false

    private val servicesMutex = Mutex()

    @Volatile
    var lastStatusText: String = "Запуск..."

    @Volatile
    var lastStatusOk: Boolean = false

    var logListener: (() -> Unit)? = null
    var statusListener: ((String, Boolean) -> Unit)? = null
    var setupProgressListener: ((String, Boolean) -> Unit)? = null

    lateinit var runtime: LinuxRuntimeManager
        private set

    companion object {
        const val CHANNEL_ID = "zerocode_runtime_channel"
        const val NOTIF_ID = 1001
        const val ACTION_STOP = "com.zerocode.app.ACTION_STOP"
        const val ACTION_AUTO_START = "com.zerocode.app.ACTION_AUTO_START"
        private const val PREFS_NAME = "zerocode_prefs"
        private const val KEY_TOR_ENABLED = "tor_enabled"
        private const val KEY_PROXY_MODE = "proxy_mode"
    }

    override fun onCreate() {
        super.onCreate()
        createNotificationChannel()
        acquireWakeLock()
        loadPreviousLogsAndCrash()

        runtime = LinuxRuntimeManager(
            context = this,
            onLog = { line -> appendLog(line) },
            onStatus = { text, ok ->
                lastStatusText = text
                lastStatusOk = ok
                statusListener?.invoke(text, ok)
                updateNotification(text)
            },
        )
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        if (intent?.action == ACTION_STOP) {
            shutdownAndStop()
            return START_NOT_STICKY
        }

        startForeground(NOTIF_ID, buildNotification("ZeroCode работает в фоне"))

        // Auto-start silently only if Ubuntu + OpenCode are already installed.
        if (isEnvironmentReady() && !runtime.isServerRunning) {
            startServicesSilently()
        }

        return START_STICKY
    }

    /**
     * When the user swipes the app away from Recents ("очистить вкладку"),
     * cleanly terminate OpenCode & server.py and stop the foreground service.
     * Pressing Home or switching apps does NOT trigger onTaskRemoved, so agents
     * continue running reliably in the background.
     */
    override fun onTaskRemoved(rootIntent: Intent?) {
        shutdownAndStop()
        super.onTaskRemoved(rootIntent)
    }

    override fun onBind(intent: Intent?): IBinder = binder

    override fun onDestroy() {
        runtime.stopAll()
        releaseWakeLock()
        serviceScope.cancel()
        super.onDestroy()
    }

    fun isOpencodeInstalled(): Boolean {
        return File(runtime.rootfsDir, "root/.opencode/bin/opencode").exists() ||
            File(runtime.rootfsDir, "usr/local/bin/opencode").exists()
    }

    fun isEnvironmentReady(): Boolean {
        return runtime.isRootfsInstalled() && isOpencodeInstalled()
    }

    fun isTorEnabled(): Boolean {
        val prefs = getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
        return prefs.getBoolean(KEY_TOR_ENABLED, false)
    }

    fun getProxyMode(): String {
        val prefs = getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
        return prefs.getString(KEY_PROXY_MODE, "tor") ?: "tor"
    }

    fun setProxyMode(mode: String, onDone: ((Boolean, String) -> Unit)? = null) {
        val clean = if (mode == "warp") "warp" else "tor"
        getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE).edit().putString(KEY_PROXY_MODE, clean).apply()
        if (isTorEnabled()) {
            setTorEnabled(true, onDone)
        } else {
            val label = if (clean == "warp") "Cloudflare WARP" else "Tor"
            onDone?.invoke(true, "Режим Swap IP: $label")
        }
    }

    fun setTorEnabled(enabled: Boolean, onDone: ((Boolean, String) -> Unit)? = null) {
        val prefs = getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
        val mode = getProxyMode()
        serviceScope.launch {
            if (enabled) {
                if (mode == "warp") {
                    runtime.stopTor()
                    if (!runtime.isWarpInstalled()) {
                        val code = runtime.installWarp()
                        if (code != 0 || !runtime.isWarpInstalled()) {
                            prefs.edit().putBoolean(KEY_TOR_ENABLED, false).apply()
                            onDone?.invoke(false, "Не удалось установить WARP (wgcf/wireproxy). См. логи")
                            return@launch
                        }
                    }
                    prefs.edit().putBoolean(KEY_TOR_ENABLED, true).apply()
                    if (!runtime.isWarpRunning) runtime.startWarp()
                    if (isOpencodeInstalled()) runtime.startOpencode(useTor = true, proxyMode = "warp")
                    onDone?.invoke(true, "Cloudflare WARP включён")
                } else {
                    runtime.stopWarp()
                    if (!runtime.isTorInstalled()) {
                        val code = runtime.installTor()
                        if (code != 0 || !runtime.isTorInstalled()) {
                            prefs.edit().putBoolean(KEY_TOR_ENABLED, false).apply()
                            onDone?.invoke(false, "Не удалось установить Tor (проверьте интернет и логи)")
                            return@launch
                        }
                    }
                    prefs.edit().putBoolean(KEY_TOR_ENABLED, true).apply()
                    if (!runtime.isTorRunning) runtime.startTor()
                    if (isOpencodeInstalled()) runtime.startOpencode(useTor = true, proxyMode = "tor")
                    onDone?.invoke(true, "Tor включён (OpenCode перезапущен через прокси)")
                }
            } else {
                prefs.edit().putBoolean(KEY_TOR_ENABLED, false).apply()
                runtime.stopTor()
                runtime.stopWarp()
                if (isOpencodeInstalled()) {
                    runtime.startOpencode(useTor = false)
                }
                onDone?.invoke(true, "Прокси выключен (прямое подключение)")
            }
        }
    }

    fun swapTorIp(onResult: (Boolean, String) -> Unit) {
        serviceScope.launch {
            val mode = getProxyMode()
            if (!isTorEnabled()) {
                val label = if (mode == "warp") "WARP" else "Tor"
                onResult(false, "Сначала включите прокси ($label) во вкладке «Ещё»")
                return@launch
            }
            if (mode == "warp") {
                val (ok, msg) = runtime.swapWarpIp()
                onResult(ok, msg)
                return@launch
            }
            if (!runtime.isTorRunning && runtime.isTorInstalled()) {
                val prevErr = runtime.lastTorError
                if (prevErr.isNotBlank()) {
                    onResult(false, "Tor упал: $prevErr (см. терминал/логи)")
                    runtime.startTor()
                } else {
                    runtime.startTor()
                    onResult(false, "Tor запускается, подождите 10–20 сек (логи: вкладка «Ещё»)")
                }
                return@launch
            }
            val (ok, msg) = runtime.swapTorIp()
            onResult(ok, msg)
        }
    }

    fun startServicesSilently() {
        serviceScope.launch {
            servicesMutex.withLock {
                runtime.extractBundledAssets()
                val torOn = isTorEnabled()
                if (torOn) {
                    if (getProxyMode() == "warp" && runtime.isWarpInstalled() && !runtime.isWarpRunning) {
                        runtime.startWarp()
                    } else if (getProxyMode() == "tor" && runtime.isTorInstalled() && !runtime.isTorRunning) {
                        runtime.startTor()
                    }
                }
                if (isOpencodeInstalled() && !runtime.isOpencodeRunning) {
                    runtime.startOpencode(useTor = torOn, proxyMode = getProxyMode())
                }
                if (!runtime.isServerRunning) {
                    runtime.startZeroCodeServer()
                }
            }
        }
    }

    fun restartServices() {
        serviceScope.launch {
            servicesMutex.withLock {
                runtime.stopAll()
                runtime.extractBundledAssets()
                val torOn = isTorEnabled()
                if (torOn && runtime.isTorInstalled()) {
                    runtime.startTor()
                }
                if (isOpencodeInstalled()) {
                    runtime.startOpencode(useTor = torOn, proxyMode = getProxyMode())
                }
                runtime.startZeroCodeServer()
            }
        }
    }

    fun runOneTimeSetup() {
        if (isBootstrapping) return
        isBootstrapping = true
        serviceScope.launch {
            try {
                if (!runtime.isRootfsInstalled()) {
                    setupProgressListener?.invoke("Шаг 1/3: Установка Ubuntu 24.04...", false)
                    val ok = runtime.setupUbuntu()
                    if (!ok) {
                        setupProgressListener?.invoke("Не удалось установить Ubuntu. Проверьте интернет и логи.", false)
                        return@launch
                    }
                } else {
                    runtime.extractBundledAssets()
                }

                if (!isOpencodeInstalled()) {
                    setupProgressListener?.invoke("Шаг 2/3: Установка OpenCode...", false)
                    runtime.installOpencode()
                }

                setupProgressListener?.invoke("Шаг 3/3: Запуск сервисов...", false)
                val torOn = isTorEnabled()
                if (torOn) {
                    if (getProxyMode() == "warp" && runtime.isWarpInstalled() && !runtime.isWarpRunning) {
                        runtime.startWarp()
                    } else if (getProxyMode() == "tor" && runtime.isTorInstalled() && !runtime.isTorRunning) {
                        runtime.startTor()
                    }
                }
                if (isOpencodeInstalled() && !runtime.isOpencodeRunning) {
                    runtime.startOpencode(useTor = torOn, proxyMode = getProxyMode())
                }
                if (!runtime.isServerRunning) {
                    runtime.startZeroCodeServer()
                }
                setupProgressListener?.invoke("Готово!", true)
            } catch (e: Throwable) {
                setupProgressListener?.invoke("Ошибка: ${e.message}", false)
                appendLog("[setup][error] ${e.message}")
            } finally {
                isBootstrapping = false
            }
        }
    }

    fun runCustomCommand(cmd: String) {
        serviceScope.launch { runtime.runCommand(cmd) }
    }

    private fun shutdownAndStop() {
        try {
            runtime.stopAll()
        } catch (_: Throwable) {
        }
        try {
            stopForeground(STOP_FOREGROUND_REMOVE)
        } catch (_: Throwable) {
        }
        stopSelf()
    }

    private fun loadPreviousLogsAndCrash() {
        try {
            val crashFile = File(filesDir, "last_crash.txt")
            if (crashFile.exists()) {
                val text = crashFile.readText()
                crashFile.delete()
                if (text.isNotBlank()) {
                    synchronized(logLines) {
                        text.lines().take(50).forEach { l ->
                            logLines.addLast(l)
                            logTotalChars += l.length + 1
                        }
                    }
                }
            }
        } catch (_: Throwable) {
        }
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
        try {
            val logFile = File(filesDir, "terminal.log")
            if (logFile.exists() && logFile.length() > 131_072L) {
                val kept = logFile.readText().takeLast(32_000)
                logFile.writeText(kept)
            }
            logFile.appendText(line + "\n")
        } catch (_: Throwable) {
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
