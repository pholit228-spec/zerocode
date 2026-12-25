package com.zerocode.app

import android.Manifest
import android.annotation.SuppressLint
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.ServiceConnection
import android.content.pm.PackageManager
import android.graphics.drawable.GradientDrawable
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.os.IBinder
import android.os.PowerManager
import android.provider.Settings
import android.view.View
import android.view.inputmethod.EditorInfo
import android.webkit.WebChromeClient
import android.webkit.WebSettings
import android.webkit.WebViewClient
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AppCompatActivity
import androidx.core.content.ContextCompat
import com.zerocode.app.databinding.ActivityMainBinding

class MainActivity : AppCompatActivity() {

    private lateinit var binding: ActivityMainBinding
    private var service: ZeroCodeService? = null
    private var bound = false
    private var terminalVisible = false
    private val uiHandler = Handler(Looper.getMainLooper())
    private var logRefreshPending = false
    private val logRefreshRunnable = Runnable {
        logRefreshPending = false
        val svc = service ?: return@Runnable
        binding.termOutput.text = svc.getLogsSnapshot()
        if (terminalVisible) {
            scrollTerminalToBottom()
        }
    }

    private fun scheduleLogRefresh() {
        if (!logRefreshPending) {
            logRefreshPending = true
            uiHandler.postDelayed(logRefreshRunnable, 120L)
        }
    }

    private val notifPermLauncher =
        registerForActivityResult(ActivityResultContracts.RequestPermission()) { }

    private val connection = object : ServiceConnection {
        override fun onServiceConnected(name: ComponentName?, binder: IBinder?) {
            val svc = (binder as ZeroCodeService.LocalBinder).getService()
            service = svc
            bound = true

            binding.termOutput.text = svc.getLogsSnapshot()
            scrollTerminalToBottom()

            svc.logListener = {
                scheduleLogRefresh()
            }
            svc.statusListener = { text, ok ->
                runOnUiThread {
                    updateStatus(text, ok)
                }
            }
        }

        override fun onServiceDisconnected(name: ComponentName?) {
            service = null
            bound = false
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        binding = ActivityMainBinding.inflate(layoutInflater)
        setContentView(binding.root)

        setupWebView()
        setupControls()
        requestNotificationPermissionIfNeeded()
        promptIgnoreBatteryOptimizationsIfNeeded()
        startAndBindService()
    }

    override fun onDestroy() {
        uiHandler.removeCallbacks(logRefreshRunnable)
        if (bound) {
            service?.logListener = null
            service?.statusListener = null
            unbindService(connection)
            bound = false
        }
        super.onDestroy()
    }

    @SuppressLint("SetJavaScriptEnabled")
    private fun setupWebView() {
        binding.webView.settings.apply {
            javaScriptEnabled = true
            domStorageEnabled = true
            databaseEnabled = true
            allowFileAccess = true
            mixedContentMode = WebSettings.MIXED_CONTENT_ALWAYS_ALLOW
            cacheMode = WebSettings.LOAD_DEFAULT
        }
        binding.webView.webViewClient = WebViewClient()
        binding.webView.webChromeClient = WebChromeClient()
        binding.webView.loadUrl("http://127.0.0.1:${LinuxRuntimeManager.ZEROCODE_PORT}")
    }

    private fun setupControls() {
        binding.btnToggleTerminal.setOnClickListener {
            terminalVisible = !terminalVisible
            binding.terminalPanel.visibility = if (terminalVisible) View.VISIBLE else View.GONE
            binding.btnToggleTerminal.text = if (terminalVisible) getString(R.string.btn_web) else getString(R.string.btn_terminal)
            if (terminalVisible) scrollTerminalToBottom()
        }

        binding.btnBattery.setOnClickListener {
            openBatteryOptimizationSettings()
        }

        binding.btnRefresh.setOnClickListener {
            if (terminalVisible) {
                service?.runStartServer()
            } else {
                binding.webView.reload()
            }
        }

        binding.btnSetupAlpine.setOnClickListener {
            service?.runSetupLinux()
        }

        binding.btnInstallOpencode.setOnClickListener {
            service?.runInstallOpencode()
        }

        binding.btnStartOpencode.setOnClickListener {
            service?.runStartOpencode()
        }

        binding.btnStartServer.setOnClickListener {
            service?.runStartServer()
        }

        binding.btnClearTerm.setOnClickListener {
            service?.clearLogs()
            binding.termOutput.text = ""
        }

        binding.btnSendCmd.setOnClickListener { submitCommand() }
        binding.cmdInput.setOnEditorActionListener { _, actionId, _ ->
            if (actionId == EditorInfo.IME_ACTION_SEND || actionId == EditorInfo.IME_ACTION_DONE) {
                submitCommand()
                true
            } else {
                false
            }
        }
    }

    private fun submitCommand() {
        val cmd = binding.cmdInput.text.toString().trim()
        if (cmd.isEmpty()) return
        binding.cmdInput.setText("")
        service?.runCustomCommand(cmd)
    }

    private fun scrollTerminalToBottom() {
        binding.termScroll.post {
            binding.termScroll.fullScroll(View.FOCUS_DOWN)
        }
    }

    private fun updateStatus(text: String, ok: Boolean) {
        binding.statusText.text = text
        val dot = binding.statusDot.background as? GradientDrawable
        val color = ContextCompat.getColor(this, if (ok) R.color.zc_green else R.color.zc_amber)
        dot?.setColor(color)
    }

    private fun startAndBindService() {
        val intent = Intent(this, ZeroCodeService::class.java).apply {
            action = ZeroCodeService.ACTION_START_ALL
        }
        ContextCompat.startForegroundService(this, intent)
        bindService(intent, connection, Context.BIND_AUTO_CREATE)
    }

    private fun requestNotificationPermissionIfNeeded() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            if (ContextCompat.checkSelfPermission(this, Manifest.permission.POST_NOTIFICATIONS)
                != PackageManager.PERMISSION_GRANTED
            ) {
                notifPermLauncher.launch(Manifest.permission.POST_NOTIFICATIONS)
            }
        }
    }

    private fun promptIgnoreBatteryOptimizationsIfNeeded() {
        val pm = getSystemService(Context.POWER_SERVICE) as PowerManager
        if (!pm.isIgnoringBatteryOptimizations(packageName)) {
            openBatteryOptimizationSettings()
        }
    }

    private fun openBatteryOptimizationSettings() {
        try {
            val intent = Intent(Settings.ACTION_REQUEST_IGNORE_BATTERY_OPTIMIZATIONS).apply {
                data = Uri.parse("package:$packageName")
            }
            startActivity(intent)
        } catch (_: Exception) {
            try {
                startActivity(Intent(Settings.ACTION_IGNORE_BATTERY_OPTIMIZATION_SETTINGS))
            } catch (_: Exception) {
            }
        }
    }

    @Deprecated("Deprecated in Java")
    override fun onBackPressed() {
        if (terminalVisible) {
            binding.btnToggleTerminal.performClick()
        } else if (binding.webView.canGoBack()) {
            binding.webView.goBack()
        } else {
            super.onBackPressed()
        }
    }
}
