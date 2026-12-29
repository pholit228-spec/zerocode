package com.zerocode.app

import android.Manifest
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.ServiceConnection
import android.content.pm.PackageManager
import android.content.res.ColorStateList
import android.graphics.BitmapFactory
import android.graphics.Color
import android.webkit.WebView
import android.widget.ImageView
import android.graphics.Typeface
import android.text.SpannableStringBuilder
import android.text.Spanned
import android.text.style.BackgroundColorSpan
import android.text.style.RelativeSizeSpan
import android.text.style.StyleSpan
import android.text.style.TypefaceSpan
import android.graphics.drawable.AnimationDrawable
import android.graphics.drawable.GradientDrawable
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import android.os.PowerManager
import android.provider.Settings
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.view.inputmethod.EditorInfo
import android.widget.EditText
import android.widget.LinearLayout
import android.widget.TextView
import android.widget.Toast
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AppCompatActivity
import androidx.core.content.ContextCompat
import androidx.lifecycle.lifecycleScope
import com.google.android.material.button.MaterialButton
import com.google.android.material.dialog.MaterialAlertDialogBuilder
import com.zerocode.app.databinding.ActivityMainBinding
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

class MainActivity : AppCompatActivity() {

    private lateinit var binding: ActivityMainBinding
    private var service: ZeroCodeService? = null
    private var bound = false

    private val uiHandler = Handler(Looper.getMainLooper())
    private var logRefreshPending = false
    private var pollJob: Job? = null
    private var streamJob: Job? = null

    private var currentTab = R.id.nav_chat
    private var currentSessionId: String? = null
    private var selectedModelId: String? = null
    private var selectedModelLabel: String = "Выбор модели"
    private var selectedReasoning: String = "medium"
    private var models: List<ModelOption> = emptyList()
    private val messages = mutableListOf<ChatMessage>()
    private val expandedReasoning = mutableSetOf<Int>()
    private var renderPending = false
    private val renderRunnable = Runnable {
        renderPending = false
        if (!isFinishing && !isDestroyed) {
            renderMessages(forceScroll = false, incremental = true)
        }
    }
    private var renderedCount = -1
    private var renderedLastSig: String? = null

    private var agentsRefreshing = false
    private var agentsSig: String? = null
    private var tradeplaceRefreshing = false
    private var tradeplaceSig: String? = null
    private var skillsRefreshing = false
    private var skillsSig: String? = null
    private var customModelsRefreshing = false
    private var customModelsSig: String? = null
    private var mcpRefreshing = false
    private var mcpSig: String? = null
    private var promptsRefreshing = false
    private var promptsSig: String? = null
    private var sessionsRefreshing = false
    private var sessionsSig: String? = null

    @Volatile
    private var isStreaming = false

    @Volatile
    private var streamCancelled = false

    private enum class OctoState { IDLE, THINKING, CODING, HAPPY }
    private var currentBarOctoState: OctoState = OctoState.IDLE
    private var currentSetupOctoState: OctoState = OctoState.IDLE
    private val mascotResetRunnable = Runnable {
        if (!isFinishing && !isDestroyed && !isStreaming) {
            currentBarOctoState = OctoState.IDLE
            binding.mascotBar.visibility = View.GONE
        }
    }

    private val notifPermLauncher =
        registerForActivityResult(ActivityResultContracts.RequestPermission()) { }

    private val skillFilePicker =
        registerForActivityResult(ActivityResultContracts.OpenDocument()) { uri ->
            if (uri != null) importSkillFromUri(uri)
        }

    private val wallpaperPicker =
        registerForActivityResult(ActivityResultContracts.OpenDocument()) { uri ->
            if (uri != null) importWallpaperFromUri(uri)
        }

    private data class PendingAttachment(val name: String, val linuxPath: String, val isImage: Boolean)
    private val pendingAttachments = mutableListOf<PendingAttachment>()
    private val attachFilePicker =
        registerForActivityResult(ActivityResultContracts.OpenDocument()) { uri ->
            if (uri != null) attachUserFileFromUri(uri)
        }

    private var activePalette: ThemePalette? = null

    private val logRefreshRunnable = Runnable {
        logRefreshPending = false
        if (isFinishing || isDestroyed) return@Runnable
        val svc = service ?: return@Runnable
        val snap = svc.getLogsSnapshot()
        if (binding.setupLogScroll.visibility == View.VISIBLE) {
            binding.setupLogText.text = snap
            binding.setupLogScroll.post { binding.setupLogScroll.fullScroll(View.FOCUS_DOWN) }
        }
        if (binding.hiddenTermCard.visibility == View.VISIBLE) {
            binding.hiddenTermOutput.text = snap
        }
    }

    private val connection = object : ServiceConnection {
        override fun onServiceConnected(name: ComponentName?, binder: IBinder?) {
            val svc = (binder as ZeroCodeService.LocalBinder).getService()
            service = svc
            bound = true

            svc.logListener = {
                if (!logRefreshPending) {
                    logRefreshPending = true
                    uiHandler.postDelayed(logRefreshRunnable, 150L)
                }
            }
            svc.statusListener = { text, ok ->
                runOnUiThread {
                    if (!isFinishing && !isDestroyed) {
                        updateStatusPill(text, ok)
                    }
                }
            }
            svc.setupProgressListener = { text, done ->
                runOnUiThread {
                    if (isFinishing || isDestroyed) return@runOnUiThread
                    binding.setupStatusText.text = text
                    if (done) {
                        setSetupOctoState(OctoState.HAPPY)
                        binding.setupProgress.visibility = View.GONE
                        binding.setupOverlay.visibility = View.GONE
                        binding.mainContainer.visibility = View.VISIBLE
                        startPolling()
                    } else if (text.startsWith("Не удалось") || text.startsWith("Ошибка")) {
                        setSetupOctoState(OctoState.IDLE)
                        binding.setupProgress.visibility = View.GONE
                        binding.btnSetupStart.isEnabled = true
                        binding.btnSetupStart.text = "Повторить"
                    } else {
                        setSetupOctoState(OctoState.THINKING)
                    }
                }
            }

            if (svc.isEnvironmentReady()) {
                binding.setupOverlay.visibility = View.GONE
                binding.mainContainer.visibility = View.VISIBLE
                svc.startServicesSilently()
                startPolling()
            } else {
                binding.setupOverlay.visibility = View.VISIBLE
                binding.mainContainer.visibility = View.GONE
                if (svc.isBootstrapping) {
                    binding.setupProgress.visibility = View.VISIBLE
                    binding.btnSetupStart.isEnabled = false
                    setSetupOctoState(OctoState.THINKING)
                } else {
                    setSetupOctoState(OctoState.IDLE)
                }
            }
            syncTorUi(svc.isTorEnabled())
            updateStatusPill(svc.lastStatusText, svc.lastStatusOk)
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

        setupNavigation()
        setupSetupScreen()
        setupChatControls()
        setupMoreControls()
        if (!getSharedPreferences("zerocode_theme", MODE_PRIVATE).contains("preset")) {
            ConfigStore.load(this)
        }
        setupThemeControls()
        applyCurrentTheme()
        setSetupOctoState(OctoState.IDLE, force = true)
        renderMessages()

        requestNotificationPermissionIfNeeded()
        promptIgnoreBatteryOptimizationsIfNeeded()
        startAndBindService()
    }

    override fun onResume() {
        super.onResume()
        if (currentSessionId != null && !isStreaming) {
            lifecycleScope.launch { syncActiveSessionFromServer() }
        }
    }

    override fun onDestroy() {
        uiHandler.removeCallbacks(logRefreshRunnable)
        uiHandler.removeCallbacks(mascotResetRunnable)
        uiHandler.removeCallbacks(renderRunnable)
        pollJob?.cancel()
        streamJob?.cancel()
        if (bound) {
            service?.logListener = null
            service?.statusListener = null
            service?.setupProgressListener = null
            unbindService(connection)
            bound = false
        }
        super.onDestroy()
    }

    private fun startAndBindService() {
        val intent = Intent(this, ZeroCodeService::class.java).apply {
            action = ZeroCodeService.ACTION_AUTO_START
        }
        ContextCompat.startForegroundService(this, intent)
        bindService(intent, connection, Context.BIND_AUTO_CREATE)
    }

    private fun setupNavigation() {
        binding.bottomNav.setOnItemSelectedListener { item ->
            currentTab = item.itemId
            binding.viewChat.visibility = if (currentTab == R.id.nav_chat) View.VISIBLE else View.GONE
            binding.viewAgents.visibility = if (currentTab == R.id.nav_agents) View.VISIBLE else View.GONE
            binding.viewTradeplace.visibility = if (currentTab == R.id.nav_tradeplace) View.VISIBLE else View.GONE
            binding.viewMore.visibility = if (currentTab == R.id.nav_more) View.VISIBLE else View.GONE
            binding.btnNewChat.visibility = if (currentTab == R.id.nav_chat) View.VISIBLE else View.GONE
            binding.btnSessionsSheet.visibility = if (currentTab == R.id.nav_chat) View.VISIBLE else View.GONE
            when (currentTab) {
                R.id.nav_agents -> lifecycleScope.launch { refreshAgents() }
                R.id.nav_tradeplace -> lifecycleScope.launch { refreshTradeplace() }
                R.id.nav_more -> lifecycleScope.launch {
                    refreshCustomModels()
                    refreshMcp()
                    refreshPrompts()
                    refreshSkills()
                    refreshSessions()
                }
            }
            true
        }
    }

    private fun setupSetupScreen() {
        binding.btnSetupStart.setOnClickListener {
            binding.btnSetupStart.isEnabled = false
            binding.setupProgress.visibility = View.VISIBLE
            binding.setupStatusText.text = "Подготовка окружения..."
            setSetupOctoState(OctoState.THINKING)
            service?.runOneTimeSetup()
        }
        binding.btnSetupToggleLogs.setOnClickListener {
            val show = binding.setupLogScroll.visibility != View.VISIBLE
            binding.setupLogScroll.visibility = if (show) View.VISIBLE else View.GONE
            binding.btnSetupToggleLogs.text = getString(if (show) R.string.setup_hide_logs else R.string.setup_show_logs)
            if (show) {
                binding.setupLogText.text = service?.getLogsSnapshot().orEmpty()
            }
        }
    }

    private fun setupChatControls() {
        binding.btnSessionsSheet.setOnClickListener {
            showSessionsDialog()
        }
        binding.btnNewChat.setOnClickListener {
            if (isStreaming) stopStream()
            currentSessionId = null
            messages.clear()
            expandedReasoning.clear()
            renderMessages(forceScroll = true)
        }

        binding.btnModelChip.setOnClickListener {
            showModelPicker()
        }

        binding.btnSwapIp.setOnClickListener {
            val svc = service ?: return@setOnClickListener
            binding.btnSwapIp.isEnabled = false
            binding.btnSwapIp.text = "Swap..."
            svc.swapTorIp { ok, msg ->
                runOnUiThread {
                    if (isFinishing || isDestroyed) return@runOnUiThread
                    binding.btnSwapIp.text = "Swap IP"
                    Toast.makeText(this, msg, Toast.LENGTH_SHORT).show()
                    uiHandler.postDelayed({
                        if (!isFinishing && !isDestroyed) binding.btnSwapIp.isEnabled = true
                    }, if (ok) 2000L else 600L)
                }
            }
        }

        binding.btnReasoningChip.setOnClickListener {
            val opts = getReasoningOptionsForSelectedModel()
            if (opts.isEmpty()) {
                Toast.makeText(this, "Эта модель не поддерживает настройку рассуждения", Toast.LENGTH_SHORT).show()
                return@setOnClickListener
            }
            val levels = opts.map { it.first }.toTypedArray()
            val labels = opts.map { it.second }.toTypedArray()
            val checked = levels.indexOf(selectedReasoning).coerceAtLeast(0)
            MaterialAlertDialogBuilder(this)
                .setTitle("Уровень рассуждения")
                .setSingleChoiceItems(labels, checked) { dlg, idx ->
                    selectedReasoning = levels[idx]
                    updateReasoningChipLabel()
                    dlg.dismiss()
                }
                .show()
        }

        binding.btnAttach.setOnClickListener {
            attachFilePicker.launch(arrayOf("*/*"))
        }
        binding.btnSend.setOnClickListener {
            if (isStreaming) {
                stopStream()
            } else {
                sendChatMessage()
            }
        }
    }

    private fun setupMoreControls() {
        binding.btnBatterySettings.setOnClickListener { openBatteryOptimizationSettings() }
        binding.btnRestartServices.setOnClickListener {
            service?.restartServices()
            Toast.makeText(this, "Перезапуск сервисов...", Toast.LENGTH_SHORT).show()
        }
        binding.btnSaveConfig.setOnClickListener {
            lifecycleScope.launch(Dispatchers.IO) {
                val ok = ConfigStore.save(this@MainActivity)
                withContext(Dispatchers.Main) {
                    Toast.makeText(
                        this@MainActivity,
                        if (ok) "Конфиг сохранён: Downloads/.zc-config.json" else "Не удалось сохранить .zc-config.json",
                        Toast.LENGTH_LONG,
                    ).show()
                }
            }
        }
        binding.btnLoadConfig.setOnClickListener {
            lifecycleScope.launch(Dispatchers.IO) {
                val ok = ConfigStore.load(this@MainActivity)
                withContext(Dispatchers.Main) {
                    if (ok) {
                        binding.switchDarkTheme.isChecked = ThemeManager.isDarkMode(this@MainActivity)
                        binding.switchAutoTheme.isChecked = ThemeManager.isAutoTheme(this@MainActivity)
                        binding.sliderBlur.value = ThemeManager.getBlur(this@MainActivity).toFloat()
                        binding.sliderDim.value = ThemeManager.getDim(this@MainActivity).toFloat()
                        binding.labelBlur.text = "Размытие обоев: ${ThemeManager.getBlur(this@MainActivity)}"
                        binding.labelDim.text = "Затемнение обоев: ${ThemeManager.getDim(this@MainActivity)}%"
                        applyCurrentTheme()
                        Toast.makeText(this@MainActivity, "Конфиг загружен из Downloads/.zc-config.json", Toast.LENGTH_LONG).show()
                    } else {
                        Toast.makeText(this@MainActivity, "Файл Downloads/.zc-config.json не найден", Toast.LENGTH_SHORT).show()
                    }
                }
            }
        }
        binding.hiddenTermScroll.setOnTouchListener { v, _ ->
            v.parent?.requestDisallowInterceptTouchEvent(true)
            false
        }
        binding.btnToggleHiddenTerm.setOnClickListener {
            val show = binding.hiddenTermCard.visibility != View.VISIBLE
            binding.hiddenTermCard.visibility = if (show) View.VISIBLE else View.GONE
            binding.btnToggleHiddenTerm.text =
                if (show) "Скрыть терминал и логи" else "Показать терминал и логи"
            if (show) {
                binding.hiddenTermOutput.text = service?.getLogsSnapshot().orEmpty()
                binding.hiddenTermScroll.post {
                    binding.hiddenTermScroll.fullScroll(View.FOCUS_DOWN)
                }
            }
        }
        binding.btnRunHiddenCmd.setOnClickListener { submitHiddenCmd() }
        binding.hiddenCmdInput.setOnEditorActionListener { _, actionId, _ ->
            if (actionId == EditorInfo.IME_ACTION_SEND || actionId == EditorInfo.IME_ACTION_DONE) {
                submitHiddenCmd()
                true
            } else false
        }
        binding.btnAddContext.setOnClickListener { showAddTradeplaceDialog() }
        binding.btnCreateAgent.setOnClickListener { showAgentEditorDialog(null) }
        binding.btnAddApiModel.setOnClickListener { showAddApiModelDialog() }
        binding.btnAddMcp.setOnClickListener { showAddMcpDialog() }
        binding.btnAddPrompt.setOnClickListener { showAddPromptDialog() }
        binding.btnImportSkill.setOnClickListener {
            skillFilePicker.launch(arrayOf("text/markdown", "text/plain", "*/*"))
        }
        binding.switchAutoSkill.setOnClickListener {
            val enabled = binding.switchAutoSkill.isChecked
            lifecycleScope.launch {
                val ok = ZeroCodeApiClient.setAutoSkill(enabled)
                if (!ok) {
                    binding.switchAutoSkill.isChecked = !enabled
                    Toast.makeText(this@MainActivity, "Сервер ещё не готов", Toast.LENGTH_SHORT).show()
                } else {
                    Toast.makeText(
                        this@MainActivity,
                        if (enabled) "Auto-skill включён" else "Auto-skill выключен",
                        Toast.LENGTH_SHORT,
                    ).show()
                }
            }
        }
        fun syncProxyModeButtons() {
            val mode = service?.getProxyMode()
                ?: getSharedPreferences("zerocode_prefs", MODE_PRIVATE).getString("proxy_mode", "tor")
                ?: "tor"
            val isWarp = mode == "warp"
            val pal = activePalette ?: ThemeManager.getActivePalette(this)
            binding.btnProxyTor.backgroundTintList = ColorStateList.valueOf(if (!isWarp) pal.primary else pal.surfaceContainer)
            binding.btnProxyTor.setTextColor(if (!isWarp) pal.onPrimary else pal.text)
            binding.btnProxyWarp.backgroundTintList = ColorStateList.valueOf(if (isWarp) pal.primary else pal.surfaceContainer)
            binding.btnProxyWarp.setTextColor(if (isWarp) pal.onPrimary else pal.text)
            binding.btnSwapIp.text = if (isWarp) "Swap IP · WARP" else "Swap IP · Tor"
        }
        syncProxyModeButtons()
        binding.btnProxyTor.setOnClickListener {
            getSharedPreferences("zerocode_prefs", MODE_PRIVATE).edit().putString("proxy_mode", "tor").apply()
            syncProxyModeButtons()
            service?.setProxyMode("tor") { _, msg ->
                runOnUiThread { Toast.makeText(this, msg, Toast.LENGTH_SHORT).show() }
            }
        }
        binding.btnProxyWarp.setOnClickListener {
            getSharedPreferences("zerocode_prefs", MODE_PRIVATE).edit().putString("proxy_mode", "warp").apply()
            syncProxyModeButtons()
            service?.setProxyMode("warp") { _, msg ->
                runOnUiThread { Toast.makeText(this, msg, Toast.LENGTH_SHORT).show() }
            }
        }
        binding.btnSwapIp.setOnLongClickListener {
            val modes = arrayOf("Tor", "Cloudflare WARP")
            val cur = if ((service?.getProxyMode() ?: "tor") == "warp") 1 else 0
            MaterialAlertDialogBuilder(this)
                .setTitle("Прокси для Swap IP")
                .setSingleChoiceItems(modes, cur) { dlg, which ->
                    val mode = if (which == 1) "warp" else "tor"
                    getSharedPreferences("zerocode_prefs", MODE_PRIVATE).edit().putString("proxy_mode", mode).apply()
                    syncProxyModeButtons()
                    service?.setProxyMode(mode) { _, msg ->
                        runOnUiThread { Toast.makeText(this, msg, Toast.LENGTH_SHORT).show() }
                    }
                    dlg.dismiss()
                }
                .show()
            true
        }
        binding.switchTor.setOnClickListener {
            val svc = service ?: return@setOnClickListener
            val target = binding.switchTor.isChecked
            binding.switchTor.isEnabled = false
            binding.torStatusText.text = if (target) {
                "Установка/запуск Tor и перезапуск OpenCode через прокси..."
            } else {
                "Отключение Tor и переход на прямое подключение..."
            }
            svc.setTorEnabled(target) { ok, msg ->
                runOnUiThread {
                    if (isFinishing || isDestroyed) return@runOnUiThread
                    binding.switchTor.isEnabled = true
                    syncTorUi(svc.isTorEnabled())
                    binding.torStatusText.text = msg
                    Toast.makeText(this, msg, Toast.LENGTH_SHORT).show()
                }
            }
        }
    }

    private fun submitHiddenCmd() {
        val cmd = binding.hiddenCmdInput.text.toString().trim()
        if (cmd.isEmpty()) return
        binding.hiddenCmdInput.setText("")
        service?.runCustomCommand(cmd)
    }

    private fun startPolling() {
        if (pollJob?.isActive == true) return
        var failStreak = 0
        var lastLoggedDetail = ""
        pollJob = lifecycleScope.launch {
            while (isActive) {
                val hs = ZeroCodeApiClient.healthStatus()
                val ok = hs.ok
                if (ok) {
                    failStreak = 0
                    lastLoggedDetail = ""
                } else {
                    failStreak++
                    val svc = service
                    if (hs.detail != lastLoggedDetail && svc != null) {
                        lastLoggedDetail = hs.detail
                        svc.appendLog("[health] ${hs.detail} (server=${svc.runtime.isServerRunning}, opencode=${svc.runtime.isOpencodeRunning})")
                    }
                    if (svc != null && svc.isEnvironmentReady() && !svc.isBootstrapping) {
                        if (!svc.runtime.isServerRunning || !svc.runtime.isOpencodeRunning) {
                            if (failStreak >= 2) {
                                svc.startServicesSilently()
                            }
                        }
                    }
                }
                updateStatusPill(if (ok) "Готов" else hs.detail, ok)
                if (ok && models.isEmpty()) {
                    models = ZeroCodeApiClient.listModels()
                    if (selectedModelId == null && models.isNotEmpty()) {
                        selectedModelId = models.first().id
                        selectedModelLabel = models.first().label
                        binding.btnModelChip.text = selectedModelLabel.take(26)
                        syncReasoningChipForSelectedModel()
                    }
                }
                if (ok && currentTab == R.id.nav_chat && currentSessionId != null && !isStreaming) {
                    syncActiveSessionFromServer()
                }
                if (ok && currentTab == R.id.nav_agents) refreshAgents()
                if (ok && currentTab == R.id.nav_tradeplace) refreshTradeplace()
                if (ok && currentTab == R.id.nav_more) {
                    refreshSkills()
                    refreshSessions()
                }
                delay(3500L)
            }
        }
    }

    private fun updateStatusPill(text: String, ok: Boolean) {
        binding.statusLabel.text = text
        val dot = binding.statusDot.background as? GradientDrawable
        val color = ContextCompat.getColor(this, if (ok) R.color.m3_success else R.color.m3_warn)
        dot?.setColor(color)
    }

    private fun showModelPicker() {
        if (models.isEmpty()) {
            Toast.makeText(this, "Загрузка списка моделей...", Toast.LENGTH_SHORT).show()
            lifecycleScope.launch {
                models = ZeroCodeApiClient.listModels()
                if (models.isNotEmpty()) showModelPicker()
            }
            return
        }
        val labels = models.map { it.label }.toTypedArray()
        val checked = models.indexOfFirst { it.id == selectedModelId }.coerceAtLeast(0)
        MaterialAlertDialogBuilder(this)
            .setTitle("Выберите модель")
            .setSingleChoiceItems(labels, checked) { dlg, idx ->
                selectedModelId = models[idx].id
                selectedModelLabel = models[idx].label
                binding.btnModelChip.text = selectedModelLabel.take(26)
                syncReasoningChipForSelectedModel()
                dlg.dismiss()
            }
            .setNeutralButton("+ API модель") { _, _ -> showAddApiModelDialog() }
            .show()
    }

    private fun reasoningLabel(level: String): String = when (level.lowercase()) {
        "off", "none" -> "Выкл ($level)"
        "minimal" -> "Минимальный (minimal)"
        "low" -> "Низкий (low)"
        "medium" -> "Средний (medium)"
        "high" -> "Высокий (high)"
        "xhigh" -> "Сверхвысокий (xhigh)"
        "max" -> "Максимум (max)"
        else -> level
    }

    private fun getReasoningOptionsForSelectedModel(): List<Pair<String, String>> {
        val m = models.firstOrNull { it.id == selectedModelId }
        if (m != null && m.variants.isNotEmpty()) {
            val list = mutableListOf("off" to "Выкл (off)")
            for (v in m.variants) {
                if (v.lowercase() != "off") {
                    list.add(v to reasoningLabel(v))
                }
            }
            return list
        }
        if (m != null && !m.supportsReasoning) {
            return emptyList()
        }
        return listOf(
            "off" to "Выкл (off)",
            "minimal" to "Минимальный (minimal)",
            "low" to "Низкий (low)",
            "medium" to "Средний (medium)",
            "high" to "Высокий (high)",
            "xhigh" to "Сверхвысокий (xhigh)",
            "max" to "Максимум (max)",
        )
    }

    private fun syncReasoningChipForSelectedModel() {
        val opts = getReasoningOptionsForSelectedModel()
        if (opts.isEmpty()) {
            selectedReasoning = "off"
        } else if (opts.none { it.first == selectedReasoning }) {
            selectedReasoning = opts.firstOrNull { it.first == "medium" }?.first
                ?: opts.firstOrNull { it.first != "off" }?.first
                ?: opts.first().first
        }
        updateReasoningChipLabel()
    }

    private fun updateReasoningChipLabel() {
        val opts = getReasoningOptionsForSelectedModel()
        binding.btnReasoningChip.text = if (opts.isEmpty()) {
            "Рассуждение: нет"
        } else {
            "Рассуждение: $selectedReasoning"
        }
    }

    private suspend fun syncActiveSessionFromServer() {
        val sid = currentSessionId ?: return
        if (isStreaming) return
        val remote = ZeroCodeApiClient.loadMessages(sid)
        if (remote.isEmpty() || isStreaming || sid != currentSessionId) return
        val changed = remote.size != messages.size ||
            remote.last().text != messages.lastOrNull()?.text ||
            remote.last().reasoning != messages.lastOrNull()?.reasoning ||
            remote.last().tools.size != messages.lastOrNull()?.tools?.size
        if (!changed) return
        withContext(Dispatchers.Main) {
            if (isFinishing || isDestroyed || isStreaming || sid != currentSessionId) return@withContext
            messages.clear()
            messages.addAll(remote)
            renderMessages(forceScroll = false)
        }
    }

    private fun sendChatMessage() {
        val rawText = binding.chatInput.text.toString().trim()
        if (rawText.isEmpty() && pendingAttachments.isEmpty()) return
        binding.chatInput.setText("")

        val attachLines = pendingAttachments.map { att ->
            if (att.isImage) "![${att.name}](${att.linuxPath})" else "[attach:${att.linuxPath}]"
        }
        val text = buildString {
            if (rawText.isNotEmpty()) append(rawText)
            if (attachLines.isNotEmpty()) {
                if (isNotEmpty()) append("\n\n")
                append(attachLines.joinToString("\n"))
            }
        }
        val promptToSend = buildString {
            if (rawText.isNotEmpty()) append(rawText)
            if (pendingAttachments.isNotEmpty()) {
                if (isNotEmpty()) append("\n\n")
                append("Прикреплённые файлы (доступны на диске):\n")
                for (att in pendingAttachments) {
                    append("- ${att.name}: `${att.linuxPath}`\n")
                }
            }
        }
        pendingAttachments.clear()
        renderAttachmentChips()

        messages.add(ChatMessage("user", text))
        val aiMsg = ChatMessage("assistant", "")
        messages.add(aiMsg)
        renderMessages()

        isStreaming = true
        streamCancelled = false
        binding.btnSend.setIconResource(R.drawable.ic_stop)
        updateStatusPill("Думает...", true)
        showMascotState(OctoState.THINKING)

        streamJob = lifecycleScope.launch(Dispatchers.IO) {
            ZeroCodeApiClient.streamChat(
                text = promptToSend,
                sessionId = currentSessionId,
                model = selectedModelId,
                reasoning = selectedReasoning,
                onSession = { sid -> currentSessionId = sid },
                onDelta = { full ->
                    aiMsg.text = full
                    runOnUiThread {
                        if (!isFinishing && !isDestroyed) {
                            showMascotState(OctoState.CODING)
                            scheduleRenderMessages()
                        }
                    }
                },
                onReasoning = { full ->
                    aiMsg.reasoning = full
                    runOnUiThread {
                        if (!isFinishing && !isDestroyed) {
                            showMascotState(OctoState.THINKING)
                            scheduleRenderMessages()
                        }
                    }
                },
                onTool = { t ->
                    if (!aiMsg.tools.contains(t)) aiMsg.tools.add(t)
                    val lower = t.lowercase()
                    val isCodingTool = lower.contains("write") || lower.contains("edit") ||
                        lower.contains("patch") || lower.contains("bash") ||
                        lower.contains("shell") || lower.contains("create") ||
                        lower.contains("code") || lower.contains("terminal")
                    runOnUiThread {
                        if (!isFinishing && !isDestroyed) {
                            showMascotState(if (isCodingTool) OctoState.CODING else OctoState.THINKING)
                            scheduleRenderMessages()
                        }
                    }
                },
                onDone = { sid ->
                    if (!sid.isNullOrBlank()) currentSessionId = sid
                    isStreaming = false
                    val isEmptyReply = aiMsg.text.isBlank() && aiMsg.reasoning.isBlank() && aiMsg.tools.isEmpty()
                    runOnUiThread {
                        if (!isFinishing && !isDestroyed) {
                            binding.btnSend.setIconResource(R.drawable.ic_arrow_up)
                            if (isEmptyReply) {
                                updateStatusPill("Пустой ответ", false)
                                showMascotState(OctoState.IDLE)
                                uiHandler.postDelayed({
                                    if (!isFinishing && !isDestroyed && !isStreaming && currentSessionId != null) {
                                        lifecycleScope.launch { syncActiveSessionFromServer() }
                                    }
                                }, 1200L)
                            } else {
                                updateStatusPill("Готов", true)
                                showMascotState(OctoState.HAPPY)
                            }
                            renderMessages()
                        }
                    }
                },
                onError = { err ->
                    if (aiMsg.text.isEmpty()) aiMsg.text = "Ошибка: $err"
                    isStreaming = false
                    runOnUiThread {
                        if (!isFinishing && !isDestroyed) {
                            binding.btnSend.setIconResource(R.drawable.ic_arrow_up)
                            updateStatusPill("Ошибка", false)
                            showMascotState(OctoState.IDLE)
                            renderMessages(forceScroll = false)
                            uiHandler.postDelayed({
                                if (!isFinishing && !isDestroyed && !isStreaming && currentSessionId != null) {
                                    lifecycleScope.launch { syncActiveSessionFromServer() }
                                }
                            }, 1500L)
                        }
                    }
                },
                isCancelled = { streamCancelled },
            )
        }
    }

    private fun stopStream() {
        streamCancelled = true
        isStreaming = false
        binding.btnSend.setIconResource(R.drawable.ic_arrow_up)
        showMascotState(OctoState.IDLE)
        val sid = currentSessionId
        if (!sid.isNullOrBlank()) {
            lifecycleScope.launch { ZeroCodeApiClient.abortSession(sid) }
        }
    }

    private fun dp(v: Int): Int = (v * resources.displayMetrics.density).toInt()

    private fun scheduleRenderMessages() {
        if (renderPending) return
        renderPending = true
        uiHandler.postDelayed(renderRunnable, 200L)
    }

    private fun isNearBottom(): Boolean {
        val scroll = binding.chatScroll
        val child = scroll.getChildAt(0) ?: return true
        val diff = child.bottom - (scroll.height + scroll.scrollY)
        return diff <= dp(140)
    }

    private fun formatMarkdown(raw: String): CharSequence {
        val pal = activePalette
        val text = raw.replace("\r\n", "\n").trimEnd()
        val ssb = SpannableStringBuilder()
        val codeBg = if (pal != null) {
            if (pal.isDark) Color.argb(140, 0, 0, 0) else pal.surfaceContainer
        } else {
            Color.argb(36, 46, 36, 68)
        }
        val inlineBg = if (pal != null) {
            Color.argb(if (pal.isDark) 58 else 32, Color.red(pal.primary), Color.green(pal.primary), Color.blue(pal.primary))
        } else {
            Color.argb(30, 110, 86, 207)
        }
        val headingColor = pal?.primary ?: ContextCompat.getColor(this, R.color.m3_primary)

        val parts = text.split("```")
        for (idx in parts.indices) {
            val part = parts[idx]
            if (idx % 2 == 1) {
                // Fenced code block
                val firstNl = part.indexOf('\n')
                val codeBody = if (firstNl in 0..24) part.substring(firstNl + 1) else part
                val start = ssb.length
                ssb.append(codeBody.trimEnd())
                val end = ssb.length
                if (end > start) {
                    ssb.setSpan(TypefaceSpan("monospace"), start, end, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE)
                    ssb.setSpan(RelativeSizeSpan(0.9f), start, end, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE)
                    ssb.setSpan(BackgroundColorSpan(codeBg), start, end, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE)
                }
                if (idx < parts.lastIndex) ssb.append("\n")
            } else {
                // Regular Markdown text (headings, lists, bold, italic, inline code)
                val lines = part.split('\n')
                for (li in lines.indices) {
                    var line = lines[li]
                    val lineStart = ssb.length
                    var headingScale = 0f
                    if (line.startsWith("### ")) {
                        line = line.substring(4)
                        headingScale = 1.08f
                    } else if (line.startsWith("## ")) {
                        line = line.substring(3)
                        headingScale = 1.15f
                    } else if (line.startsWith("# ")) {
                        line = line.substring(2)
                        headingScale = 1.24f
                    } else if (line.startsWith("- ") || line.startsWith("* ")) {
                        line = "• " + line.substring(2)
                    }

                    // Parse inline **bold**, `code`, and *italic*
                    var pos = 0
                    while (pos < line.length) {
                        when {
                            line.startsWith("**", pos) -> {
                                val close = line.indexOf("**", pos + 2)
                                if (close > pos + 2) {
                                    val st = ssb.length
                                    ssb.append(line.substring(pos + 2, close))
                                    ssb.setSpan(StyleSpan(Typeface.BOLD), st, ssb.length, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE)
                                    pos = close + 2
                                } else {
                                    ssb.append(line[pos])
                                    pos++
                                }
                            }
                            line[pos] == '`' -> {
                                val close = line.indexOf('`', pos + 1)
                                if (close > pos + 1) {
                                    val st = ssb.length
                                    ssb.append(line.substring(pos + 1, close))
                                    ssb.setSpan(TypefaceSpan("monospace"), st, ssb.length, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE)
                                    ssb.setSpan(BackgroundColorSpan(inlineBg), st, ssb.length, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE)
                                    pos = close + 1
                                } else {
                                    ssb.append(line[pos])
                                    pos++
                                }
                            }
                            line[pos] == '*' -> {
                                val close = line.indexOf('*', pos + 1)
                                if (close > pos + 1 && !line.substring(pos + 1, close).contains(' ')) {
                                    val st = ssb.length
                                    ssb.append(line.substring(pos + 1, close))
                                    ssb.setSpan(StyleSpan(Typeface.ITALIC), st, ssb.length, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE)
                                    pos = close + 1
                                } else {
                                    ssb.append(line[pos])
                                    pos++
                                }
                            }
                            else -> {
                                ssb.append(line[pos])
                                pos++
                            }
                        }
                    }

                    if (headingScale > 0f && ssb.length > lineStart) {
                        ssb.setSpan(StyleSpan(Typeface.BOLD), lineStart, ssb.length, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE)
                        ssb.setSpan(RelativeSizeSpan(headingScale), lineStart, ssb.length, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE)
                        ssb.setSpan(android.text.style.ForegroundColorSpan(headingColor), lineStart, ssb.length, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE)
                    }
                    if (li < lines.lastIndex) ssb.append("\n")
                }
            }
        }
        return ssb
    }

    private fun attachUserFileFromUri(uri: Uri) {
        lifecycleScope.launch(kotlinx.coroutines.Dispatchers.IO) {
            try {
                var fileName = "file_${System.currentTimeMillis()}"
                contentResolver.query(uri, null, null, null, null)?.use { c ->
                    val idx = c.getColumnIndex(android.provider.OpenableColumns.DISPLAY_NAME)
                    if (idx >= 0 && c.moveToFirst()) {
                        fileName = c.getString(idx) ?: fileName
                    }
                }
                val safeName = "${System.currentTimeMillis()}_${fileName.replace(Regex("[^a-zA-Z0-9._-]"), "_")}"
                val rootfs = service?.runtime?.rootfsDir ?: java.io.File(filesDir, "ubuntu")
                val attDir = java.io.File(rootfs, "root/projects/.attachments")
                attDir.mkdirs()
                val dest = java.io.File(attDir, safeName)
                contentResolver.openInputStream(uri)?.use { input ->
                    dest.outputStream().use { output -> input.copyTo(output) }
                } ?: return@launch
                val lower = fileName.lowercase()
                val isImg = lower.endsWith(".png") || lower.endsWith(".jpg") ||
                    lower.endsWith(".jpeg") || lower.endsWith(".webp") || lower.endsWith(".gif")
                val linuxPath = "/root/projects/.attachments/$safeName"
                withContext(Dispatchers.Main) {
                    pendingAttachments.add(PendingAttachment(fileName, linuxPath, isImg))
                    renderAttachmentChips()
                    Toast.makeText(this@MainActivity, "Прикреплено: $fileName", Toast.LENGTH_SHORT).show()
                }
            } catch (e: Throwable) {
                withContext(Dispatchers.Main) {
                    Toast.makeText(this@MainActivity, "Ошибка прикрепления: ${e.message}", Toast.LENGTH_SHORT).show()
                }
            }
        }
    }

    private fun renderAttachmentChips() {
        val bar = binding.attachmentBar
        val row = binding.attachmentChips
        row.removeAllViews()
        if (pendingAttachments.isEmpty()) {
            bar.visibility = View.GONE
            return
        }
        bar.visibility = View.VISIBLE
        for (i in pendingAttachments.indices) {
            val att = pendingAttachments[i]
            val chip = MaterialButton(
                this,
                null,
                com.google.android.material.R.attr.materialButtonOutlinedStyle,
            ).apply {
                text = "${att.name.take(18)}  ×"
                textSize = 11.5f
                cornerRadius = dp(16)
                insetTop = 0
                insetBottom = 0
                layoutParams = LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.WRAP_CONTENT,
                    dp(32),
                ).apply { marginEnd = dp(6) }
                setOnClickListener {
                    if (i in pendingAttachments.indices) {
                        pendingAttachments.removeAt(i)
                        renderAttachmentChips()
                    }
                }
            }
            row.addView(chip)
        }
    }

    private fun stripSystemPrefix(raw: String): String {
        var s = raw
        if (s.contains("<!--ZC_SYS_END-->")) {
            s = s.substringAfter("<!--ZC_SYS_END-->").trimStart('\r', '\n')
        }
        val markers = listOf(
            "[ZeroCode CLI для управления агентами и Tradeplace",
            "[Системные промпты пользователя]:",
            "[Доступные файлы Skills",
            "[Auto-skill ВКЛЮЧЁН]:",
            "[Доступные MCP-серверы",
            "[ZeroCode UI]:",
        )
        if (markers.any { s.trimStart().startsWith(it) }) {
            val blocks = s.split("\n\n")
            val kept = mutableListOf<String>()
            var skipping = true
            for (b in blocks) {
                val bs = b.trimStart()
                if (skipping && (
                        markers.any { bs.startsWith(it) } ||
                        bs.startsWith("- ") ||
                        bs.startsWith("### ") ||
                        bs.contains("zc-agent") ||
                        bs.contains("SKILL.md") ||
                        bs.contains("mcp_request") ||
                        bs.contains("[ZeroCode UI]:")
                    )
                ) {
                    continue
                }
                skipping = false
                kept.add(b)
            }
            if (kept.isNotEmpty()) s = kept.joinToString("\n\n").trim()
        }
        return s.ifBlank { raw }
    }

    private fun buildTextBubble(content: String, isUser: Boolean): TextView = TextView(this).apply {
        text = if (isUser) stripSystemPrefix(content) else formatMarkdown(content)
        val pal = activePalette
        if (isUser && pal != null) {
            background = GradientDrawable().apply {
                shape = GradientDrawable.RECTANGLE
                val expr = ThemeManager.isExpressive(this@MainActivity)
                val r = dp(if (expr) 22 else 14).toFloat()
                val tail = dp(if (expr) 6 else 14).toFloat()
                cornerRadii = floatArrayOf(r, r, r, r, tail, tail, r, r)
                setColor(pal.primaryContainer)
            }
            setTextColor(pal.onPrimaryContainer)
        } else if (!isUser && pal != null) {
            background = GradientDrawable().apply {
                shape = GradientDrawable.RECTANGLE
                val expr = ThemeManager.isExpressive(this@MainActivity)
                val r = dp(if (expr) 22 else 14).toFloat()
                val tail = dp(if (expr) 6 else 14).toFloat()
                cornerRadii = floatArrayOf(r, r, r, r, r, r, tail, tail)
                setColor(pal.surface)
            }
            setTextColor(pal.text)
        } else {
            background = ContextCompat.getDrawable(
                this@MainActivity,
                if (isUser) R.drawable.bg_bubble_user else R.drawable.bg_bubble_ai,
            )
            setTextColor(
                ContextCompat.getColor(
                    this@MainActivity,
                    if (isUser) R.color.m3_on_primary_container else R.color.m3_text,
                ),
            )
        }
        textSize = 14f
        setTypeface(Typeface.DEFAULT, Typeface.NORMAL)
        setLineSpacing(dp(3).toFloat(), 1.15f)
        setTextIsSelectable(true)
        setPadding(dp(15), dp(11), dp(15), dp(11))
        layoutParams = LinearLayout.LayoutParams(
            ViewGroup.LayoutParams.WRAP_CONTENT,
            ViewGroup.LayoutParams.WRAP_CONTENT,
        ).apply {
            if (isUser) marginStart = dp(48) else marginEnd = dp(16)
        }
    }

    private fun extractWidgetsFromText(text: String): List<Pair<String, String>> {
        val regex = Regex("```(widget|html|svg|canvas)\\s*\n([\\s\\S]*?)```", RegexOption.IGNORE_CASE)
        return regex.findAll(text).map { m ->
            m.groupValues[1].lowercase() to m.groupValues[2].trim()
        }.toList()
    }

    private fun stripWidgetBlocksForText(text: String): String {
        val widgetRegex = Regex("```(widget|html|svg|canvas)\\s*\n[\\s\\S]*?```", RegexOption.IGNORE_CASE)
        val imgRegex = Regex("!\\[[^\\]]*]\\((/root/[^)]+)\\)")
        val attachRegex = Regex("\\[attach:(/root/[^\\]]+)]")
        var out = widgetRegex.replace(text, "")
        out = imgRegex.replace(out, "")
        out = attachRegex.replace(out) { m -> java.io.File(m.groupValues[1].trim()).name }
        out = out.replace(Regex("\n{3,}"), "\n\n")
        return out.trim()
    }

    private fun buildInteractiveWidgetCard(lang: String, code: String): View {
        val pal = activePalette
        val card = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            background = GradientDrawable().apply {
                shape = GradientDrawable.RECTANGLE
                cornerRadius = dp(18).toFloat()
                setColor(pal?.surface ?: Color.WHITE)
            }
            setPadding(dp(8), dp(8), dp(8), dp(8))
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT,
            ).apply { topMargin = dp(8) }
        }

        val header = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(dp(6), 0, dp(4), dp(6))
        }
        header.addView(TextView(this).apply {
            text = "Интерактивный виджет ($lang)"
            setTextColor(pal?.primary ?: ContextCompat.getColor(this@MainActivity, R.color.m3_primary))
            textSize = 12f
            setTypeface(null, Typeface.BOLD)
            layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
        })

        val codeView = TextView(this).apply {
            text = code
            typeface = Typeface.MONOSPACE
            textSize = 10.5f
            setTextColor(pal?.textSecondary ?: Color.DKGRAY)
            setPadding(dp(8), dp(8), dp(8), dp(8))
            visibility = View.GONE
            setTextIsSelectable(true)
        }

        val wrappedHtml = if (lang == "svg" || (code.startsWith("<svg") && !code.contains("<html"))) {
            "<!DOCTYPE html><html><head><meta name='viewport' content='width=device-width,initial-scale=1'>" +
                "<style>html,body{margin:0;padding:0;background:transparent;display:flex;align-items:center;justify-content:center;width:100%;height:100%;}</style>" +
                "</head><body>$code</body></html>"
        } else if (!code.contains("<html", ignoreCase = true)) {
            "<!DOCTYPE html><html><head><meta name='viewport' content='width=device-width,initial-scale=1'>" +
                "<style>html,body{margin:0;padding:8px;font-family:sans-serif;background:transparent;box-sizing:border-box;}</style>" +
                "</head><body>$code</body></html>"
        } else code

        val webView = WebView(this).apply {
            settings.javaScriptEnabled = true
            settings.domStorageEnabled = true
            setBackgroundColor(Color.TRANSPARENT)
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                dp(260),
            )
            loadDataWithBaseURL("about:blank", wrappedHtml, "text/html", "UTF-8", null)
        }

        header.addView(MaterialButton(
            this,
            null,
            com.google.android.material.R.attr.materialButtonOutlinedStyle,
        ).apply {
            text = "Код"
            textSize = 11f
            cornerRadius = dp(14)
            insetTop = 0
            insetBottom = 0
            layoutParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, dp(30))
            setOnClickListener {
                val showCode = codeView.visibility != View.VISIBLE
                codeView.visibility = if (showCode) View.VISIBLE else View.GONE
                webView.visibility = if (showCode) View.GONE else View.VISIBLE
                text = if (showCode) "Виджет" else "Код"
            }
        })

        card.addView(header)
        card.addView(webView)
        card.addView(codeView)
        return card
    }

    private fun humanFileSize(bytes: Long): String {
        return when {
            bytes < 1024L -> "$bytes Б"
            bytes < 1024L * 1024L -> "${(bytes / 1024.0).let { if (it < 10) "%.1f".format(it) else "${it.toInt()}" }} КБ"
            else -> "${"%.1f".format(bytes / (1024.0 * 1024.0))} МБ"
        }
    }

    private fun saveFileToDownloads(hostFile: java.io.File, displayName: String) {
        if (!hostFile.isFile) {
            Toast.makeText(this, "Файл не найден: $displayName", Toast.LENGTH_SHORT).show()
            return
        }
        lifecycleScope.launch(Dispatchers.IO) {
            try {
                val ext = displayName.substringAfterLast('.', "").lowercase()
                val mime = android.webkit.MimeTypeMap.getSingleton()
                    .getMimeTypeFromExtension(ext) ?: "application/octet-stream"
                if (android.os.Build.VERSION.SDK_INT >= android.os.Build.VERSION_CODES.Q) {
                    val values = android.content.ContentValues().apply {
                        put(android.provider.MediaStore.Downloads.DISPLAY_NAME, displayName)
                        put(android.provider.MediaStore.Downloads.MIME_TYPE, mime)
                        put(
                            android.provider.MediaStore.Downloads.RELATIVE_PATH,
                            android.os.Environment.DIRECTORY_DOWNLOADS + "/ZeroCode",
                        )
                    }
                    val uri = contentResolver.insert(
                        android.provider.MediaStore.Downloads.EXTERNAL_CONTENT_URI,
                        values,
                    ) ?: throw IllegalStateException("Не удалось создать файл в Загрузках")
                    contentResolver.openOutputStream(uri)?.use { out ->
                        hostFile.inputStream().use { inp -> inp.copyTo(out) }
                    }
                } else {
                    val dlDir = java.io.File(
                        android.os.Environment.getExternalStoragePublicDirectory(
                            android.os.Environment.DIRECTORY_DOWNLOADS,
                        ),
                        "ZeroCode",
                    )
                    dlDir.mkdirs()
                    val dest = java.io.File(dlDir, displayName)
                    hostFile.copyTo(dest, overwrite = true)
                }
                withContext(Dispatchers.Main) {
                    Toast.makeText(
                        this@MainActivity,
                        "Сохранено в Загрузки/ZeroCode/$displayName",
                        Toast.LENGTH_LONG,
                    ).show()
                }
            } catch (e: Throwable) {
                withContext(Dispatchers.Main) {
                    Toast.makeText(
                        this@MainActivity,
                        "Ошибка сохранения: ${e.message}",
                        Toast.LENGTH_LONG,
                    ).show()
                }
            }
        }
    }

    private fun buildDownloadFileRow(hostFile: java.io.File, lpath: String, pal: ThemePalette, expr: Boolean): View {
        val fname = java.io.File(lpath).name
        val sizeStr = if (hostFile.isFile) " · ${humanFileSize(hostFile.length())}" else ""
        val card = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            background = GradientDrawable().apply {
                shape = GradientDrawable.RECTANGLE
                cornerRadius = dp(if (expr) 18 else 12).toFloat()
                setColor(pal.surface)
                setStroke(dp(1), Color.argb(if (pal.isDark) 52 else 28, Color.red(pal.primary), Color.green(pal.primary), Color.blue(pal.primary)))
            }
            setPadding(dp(12), dp(8), dp(8), dp(8))
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT,
            ).apply {
                topMargin = dp(6)
                marginEnd = dp(16)
            }
        }
        card.addView(TextView(this).apply {
            this.text = "$fname$sizeStr"
            setTextColor(pal.text)
            textSize = 12.5f
            maxLines = 1
            ellipsize = android.text.TextUtils.TruncateAt.MIDDLE
            layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f).apply {
                marginEnd = dp(8)
            }
        })
        card.addView(MaterialButton(this).apply {
            elevation = 0f
            this.text = "Скачать"
            textSize = 11.5f
            cornerRadius = dp(if (expr) 16 else 10)
            insetTop = 0
            insetBottom = 0
            minWidth = 0
            minHeight = 0
            setPadding(dp(12), dp(6), dp(12), dp(6))
            backgroundTintList = ColorStateList.valueOf(pal.primary)
            setTextColor(pal.onPrimary)
            isEnabled = hostFile.isFile
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT,
                dp(32),
            )
            setOnClickListener { saveFileToDownloads(hostFile, fname) }
        })
        return card
    }

    private fun addInlineAttachmentsToRow(row: LinearLayout, text: String) {
        val pal = activePalette ?: ThemeManager.getActivePalette(this)
        val expr = ThemeManager.isExpressive(this)
        val rootfs = service?.runtime?.rootfsDir ?: java.io.File(filesDir, "ubuntu")
        val imgRegex = Regex("!\\[[^\\]]*]\\((/root/[^)]+)\\)")
        val fileRegex = Regex("\\[attach:(/root/[^\\]]+)]")

        val seen = mutableSetOf<String>()
        for (m in imgRegex.findAll(text)) {
            val lpath = m.groupValues[1].trim()
            if (!seen.add(lpath)) continue
            val hostFile = java.io.File(rootfs, lpath.removePrefix("/"))
            if (hostFile.isFile) {
                try {
                    val bmp = BitmapFactory.decodeFile(hostFile.absolutePath)
                    if (bmp != null) {
                        row.addView(ImageView(this).apply {
                            setImageBitmap(bmp)
                            adjustViewBounds = true
                            maxHeight = dp(260)
                            scaleType = ImageView.ScaleType.FIT_CENTER
                            layoutParams = LinearLayout.LayoutParams(
                                ViewGroup.LayoutParams.MATCH_PARENT,
                                ViewGroup.LayoutParams.WRAP_CONTENT,
                            ).apply {
                                topMargin = dp(8)
                                marginEnd = dp(16)
                            }
                            setOnClickListener {
                                saveFileToDownloads(hostFile, java.io.File(lpath).name)
                            }
                        })
                    }
                } catch (_: Throwable) {
                }
            }
            if (hostFile.isFile) {
                row.addView(buildDownloadFileRow(hostFile, lpath, pal, expr))
            }
        }
        for (m in fileRegex.findAll(text)) {
            val lpath = m.groupValues[1].trim()
            if (!seen.add(lpath)) continue
            val hostFile = java.io.File(rootfs, lpath.removePrefix("/"))
            if (hostFile.isFile) {
                row.addView(buildDownloadFileRow(hostFile, lpath, pal, expr))
            }
        }
    }

    private fun messageRowSig(msg: ChatMessage): String =
        if (msg.role == "user") "u\u0001${msg.text}"
        else "a\u0001${msg.text}\u0001${msg.reasoning}\u0001${msg.tools.joinToString(",")}\u0001$isStreaming"

    private fun buildMessageRow(idx: Int, msg: ChatMessage): LinearLayout? {
        val lastIdx = messages.lastIndex
        val isUser = msg.role == "user"
        val row = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            gravity = if (isUser) Gravity.END else Gravity.START
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT,
            ).apply { bottomMargin = dp(10) }
        }

        if (!isUser && msg.reasoning.isNotBlank()) {
            val isOpen = expandedReasoning.contains(idx)
            val rBox = LinearLayout(this).apply {
                orientation = LinearLayout.VERTICAL
                background = GradientDrawable().apply {
                    shape = GradientDrawable.RECTANGLE
                    cornerRadius = dp(14).toFloat()
                    setColor(activePalette?.reasoningBg ?: ContextCompat.getColor(this@MainActivity, R.color.m3_surface_container))
                }
                setPadding(dp(12), dp(8), dp(12), dp(8))
                layoutParams = LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT,
                    ViewGroup.LayoutParams.WRAP_CONTENT,
                ).apply { bottomMargin = dp(6) }
            }
            val rText = TextView(this).apply {
                text = msg.reasoning.trim()
                setTextColor(activePalette?.textSecondary ?: ContextCompat.getColor(this@MainActivity, R.color.m3_text_secondary))
                textSize = 12f
                setPadding(0, dp(6), 0, 0)
                setTextIsSelectable(true)
                visibility = if (isOpen) View.VISIBLE else View.GONE
            }
            val rHeader = TextView(this).apply {
                text = if (isOpen) "▾ Рассуждение (нажмите, чтобы свернуть)" else "▸ Рассуждение (нажмите, чтобы раскрыть)"
                setTextColor(activePalette?.primary ?: ContextCompat.getColor(this@MainActivity, R.color.m3_primary))
                textSize = 12f
                setTypeface(null, Typeface.BOLD)
                setOnClickListener {
                    val nowOpen = !expandedReasoning.contains(idx)
                    if (nowOpen) expandedReasoning.add(idx) else expandedReasoning.remove(idx)
                    rText.visibility = if (nowOpen) View.VISIBLE else View.GONE
                    text = if (nowOpen) "▾ Рассуждение (нажмите, чтобы свернуть)" else "▸ Рассуждение (нажмите, чтобы раскрыть)"
                }
            }
            rBox.addView(rHeader)
            rBox.addView(rText)
            row.addView(rBox)
        }

        if (!isUser && msg.tools.isNotEmpty()) {
            val tRow = LinearLayout(this).apply {
                orientation = LinearLayout.HORIZONTAL
                layoutParams = LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.WRAP_CONTENT,
                    ViewGroup.LayoutParams.WRAP_CONTENT,
                ).apply { bottomMargin = dp(6) }
            }
            for (tName in msg.tools.takeLast(6)) {
                tRow.addView(TextView(this).apply {
                    text = tName
                    background = ContextCompat.getDrawable(this@MainActivity, R.drawable.bg_pill)
                    setTextColor(ContextCompat.getColor(this@MainActivity, R.color.m3_on_secondary_container))
                    textSize = 11f
                    setPadding(dp(10), dp(3), dp(10), dp(3))
                    layoutParams = LinearLayout.LayoutParams(
                        ViewGroup.LayoutParams.WRAP_CONTENT,
                        ViewGroup.LayoutParams.WRAP_CONTENT,
                    ).apply { marginEnd = dp(6) }
                })
            }
            row.addView(tRow)
        }

        val showBubble = msg.text.isNotBlank() ||
            (!isUser && isStreaming && idx == lastIdx && msg.reasoning.isBlank() && msg.tools.isEmpty())

        if (showBubble) {
            if (!isUser && msg.text.isNotBlank()) {
                val widgetViews = extractWidgetsFromText(msg.text)
                val displayText = stripWidgetBlocksForText(msg.text)
                if (displayText.isNotBlank()) {
                    row.addView(buildTextBubble(displayText, isUser = false))
                }
                for ((lang, code) in widgetViews) {
                    row.addView(buildInteractiveWidgetCard(lang, code))
                }
                addInlineAttachmentsToRow(row, msg.text)
            } else {
                val txt = if (msg.text.isNotBlank()) msg.text.trim() else "..."
                row.addView(buildTextBubble(txt, isUser = isUser))
                if (isUser && msg.text.isNotBlank()) {
                    val cleanUserText = stripSystemPrefix(msg.text)
                    if (cleanUserText.isNotBlank()) {
                        addInlineAttachmentsToRow(row, cleanUserText)
                    }
                }
            }
        }

        return if (row.childCount > 0) row else null
    }

    private fun renderMessages(forceScroll: Boolean = true, incremental: Boolean = false) {
        val shouldStickBottom = forceScroll || isNearBottom()
        val prevScrollY = binding.chatScroll.scrollY
        val list = binding.chatList

        val lastSig = if (messages.isNotEmpty()) messageRowSig(messages.last()) else null
        if (incremental && messages.isNotEmpty() && renderedCount == messages.size &&
            list.childCount == messages.size && lastSig != null
        ) {
            if (lastSig == renderedLastSig) {
                if (shouldStickBottom) {
                    binding.chatScroll.post { binding.chatScroll.fullScroll(View.FOCUS_DOWN) }
                }
                return
            }
            val idx = messages.lastIndex
            val newRow = buildMessageRow(idx, messages[idx])
            if (newRow != null) {
                list.removeViewAt(list.childCount - 1)
                list.addView(newRow)
                renderedLastSig = lastSig
                if (shouldStickBottom) {
                    binding.chatScroll.post { binding.chatScroll.fullScroll(View.FOCUS_DOWN) }
                } else {
                    binding.chatScroll.post { binding.chatScroll.scrollTo(0, prevScrollY) }
                }
                return
            }
        }

        list.removeAllViews()
        renderedCount = messages.size
        renderedLastSig = lastSig

        if (messages.isEmpty()) {
            val card = LinearLayout(this).apply {
                orientation = LinearLayout.VERTICAL
                gravity = Gravity.CENTER
                background = ContextCompat.getDrawable(this@MainActivity, R.drawable.bg_card)
                setPadding(dp(22), dp(28), dp(22), dp(28))
                layoutParams = LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT,
                    ViewGroup.LayoutParams.WRAP_CONTENT,
                ).apply { topMargin = dp(24) }
            }
            val welcomeFrame = android.widget.FrameLayout(this).apply {
                layoutParams = LinearLayout.LayoutParams(dp(156), dp(156)).apply {
                    bottomMargin = dp(10)
                }
            }
            val pal = activePalette
            welcomeFrame.addView(MaterialShapeView(this).apply {
                layoutParams = android.widget.FrameLayout.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT,
                    ViewGroup.LayoutParams.MATCH_PARENT,
                )
                setShapeColor(pal?.primaryContainer ?: ContextCompat.getColor(this@MainActivity, R.color.m3_primary_container))
                setShapeImmediate(
                    if (ThemeManager.isExpressive(this@MainActivity)) MaterialShapeView.ShapeKind.CLOVER
                    else MaterialShapeView.ShapeKind.SQUIRCLE,
                )
                setGentleSpin(ThemeManager.isExpressive(this@MainActivity))
            })
            welcomeFrame.addView(PixelImageView(this).apply {
                layoutParams = android.widget.FrameLayout.LayoutParams(dp(112), dp(112)).apply {
                    gravity = Gravity.CENTER
                }
                scaleType = android.widget.ImageView.ScaleType.FIT_CENTER
                contentDescription = "ZerOctopus"
                applyOctoAnimation(this, OctoState.IDLE)
            })
            card.addView(welcomeFrame)
            card.addView(TextView(this).apply {
                text = "ZeroCode готов к работе"
                setTextColor(ContextCompat.getColor(this@MainActivity, R.color.m3_text))
                textSize = 18f
                setTypeface(null, Typeface.BOLD)
                gravity = Gravity.CENTER
            })
            card.addView(TextView(this).apply {
                text = "Выберите модель выше и поставьте задачу. Агенты продолжат работать, даже если свернуть приложение."
                setTextColor(ContextCompat.getColor(this@MainActivity, R.color.m3_text_secondary))
                textSize = 13.5f
                gravity = Gravity.CENTER
                setPadding(0, dp(8), 0, 0)
            })
            list.addView(card)
            return
        }

        for ((idx, msg) in messages.withIndex()) {
            val row = buildMessageRow(idx, msg) ?: continue
            list.addView(row)
        }

        if (shouldStickBottom) {
            binding.chatScroll.post { binding.chatScroll.fullScroll(View.FOCUS_DOWN) }
        } else {
            binding.chatScroll.post { binding.chatScroll.scrollTo(0, prevScrollY) }
        }
    }

    private fun makeThemedCardBg(pal: ThemePalette, expr: Boolean): GradientDrawable {
        val hasWp = ThemeManager.hasWallpaper(this)
        val fill = if (hasWp) {
            Color.argb(if (pal.isDark) 236 else 242, Color.red(pal.surface), Color.green(pal.surface), Color.blue(pal.surface))
        } else {
            pal.surface
        }
        return GradientDrawable().apply {
            shape = GradientDrawable.RECTANGLE
            cornerRadius = dp(if (expr) 24 else 14).toFloat()
            setColor(fill)
            setStroke(
                dp(1),
                Color.argb(if (pal.isDark) 46 else 24, Color.red(pal.primary), Color.green(pal.primary), Color.blue(pal.primary)),
            )
        }
    }

    private fun makeThemedPillBg(pal: ThemePalette): GradientDrawable {
        return GradientDrawable().apply {
            shape = GradientDrawable.RECTANGLE
            cornerRadius = dp(999).toFloat()
            setColor(pal.surfaceContainer)
        }
    }

    private suspend fun refreshAgents() {
        if (agentsRefreshing) return
        agentsRefreshing = true
        try {
            val agents = ZeroCodeApiClient.listAgents()
            withContext(Dispatchers.Main) {
                if (isFinishing || isDestroyed) return@withContext
                val sig = agents.joinToString("\u0002") { "${it.id}\u0001${it.name}\u0001${it.role}\u0001${it.status}\u0001${it.error}\u0001${it.lastOutput}\u0001${it.lastTask}\u0001${it.model}\u0001${it.systemPrompt}" }
                val container = binding.agentsList
                if (sig == agentsSig && container.childCount > 0) return@withContext
                agentsSig = sig
                val pal = activePalette ?: ThemeManager.getActivePalette(this@MainActivity)
                val expr = ThemeManager.isExpressive(this@MainActivity)
                container.removeAllViews()
                if (agents.isEmpty()) {
                    container.addView(emptyCard("Агенты пока не загружены. Подождите подключения к серверу."))
                    return@withContext
                }
                for (ag in agents) {
                    val card = LinearLayout(this@MainActivity).apply {
                        orientation = LinearLayout.VERTICAL
                        background = makeThemedCardBg(pal, expr)
                        setPadding(dp(16), dp(14), dp(16), dp(14))
                        layoutParams = LinearLayout.LayoutParams(
                            ViewGroup.LayoutParams.MATCH_PARENT,
                            ViewGroup.LayoutParams.WRAP_CONTENT,
                        ).apply { bottomMargin = dp(12) }
                    }

                    val header = LinearLayout(this@MainActivity).apply {
                        orientation = LinearLayout.HORIZONTAL
                        gravity = Gravity.CENTER_VERTICAL
                    }
                    header.addView(TextView(this@MainActivity).apply {
                        text = "${ag.name} · ${ag.role}"
                        setTextColor(pal.text)
                        textSize = 15.5f
                        setTypeface(null, Typeface.BOLD)
                        layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
                    })
                    val statusColor = when (ag.status) {
                        "running" -> pal.primary
                        "completed" -> ContextCompat.getColor(this@MainActivity, R.color.m3_success)
                        "error" -> ContextCompat.getColor(this@MainActivity, R.color.m3_error)
                        else -> pal.textSecondary
                    }
                    header.addView(TextView(this@MainActivity).apply {
                        text = ag.status
                        setTextColor(statusColor)
                        textSize = 11.5f
                        setTypeface(null, Typeface.BOLD)
                        background = makeThemedPillBg(pal)
                        setPadding(dp(10), dp(3), dp(10), dp(3))
                    })
                    card.addView(header)

                    val preview = ag.error ?: ag.lastOutput.take(260).ifBlank { ag.lastTask }
                    if (preview.isNotBlank()) {
                        card.addView(TextView(this@MainActivity).apply {
                            text = preview
                            setTextColor(pal.textSecondary)
                            textSize = 12.5f
                            maxLines = 4
                            setPadding(0, dp(8), 0, dp(8))
                        })
                    }

                    val btn = MaterialButton(this@MainActivity).apply {
                        elevation = 0f
                        text = if (ag.status == "running") "Остановить" else "Запустить задачу"
                        cornerRadius = dp(if (expr) 20 else 12)
                        backgroundTintList = ColorStateList.valueOf(
                            if (ag.status == "running") {
                                ContextCompat.getColor(this@MainActivity, R.color.m3_error_bg)
                            } else {
                                pal.primaryContainer
                            },
                        )
                        setTextColor(
                            if (ag.status == "running") {
                                ContextCompat.getColor(this@MainActivity, R.color.m3_error)
                            } else {
                                pal.onPrimaryContainer
                            },
                        )
                        setOnClickListener {
                            if (ag.status == "running") {
                                lifecycleScope.launch {
                                    ZeroCodeApiClient.stopAgent(ag.id)
                                    refreshAgents()
                                }
                            } else {
                                showStartAgentDialog(ag)
                            }
                        }
                    }
                    card.addView(btn)

                    val actRow = LinearLayout(this@MainActivity).apply {
                        orientation = LinearLayout.HORIZONTAL
                        layoutParams = LinearLayout.LayoutParams(
                            ViewGroup.LayoutParams.MATCH_PARENT,
                            ViewGroup.LayoutParams.WRAP_CONTENT,
                        ).apply { topMargin = dp(6) }
                    }
                    actRow.addView(MaterialButton(
                        this@MainActivity,
                        null,
                        com.google.android.material.R.attr.materialButtonOutlinedStyle,
                    ).apply {
                        text = "Промпт / Изменить"
                        textSize = 12f
                        cornerRadius = dp(if (expr) 18 else 10)
                        backgroundTintList = ColorStateList.valueOf(Color.TRANSPARENT)
                        strokeColor = ColorStateList.valueOf(pal.primary)
                        setTextColor(pal.primary)
                        layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f).apply {
                            marginEnd = dp(6)
                        }
                        setOnClickListener { showAgentEditorDialog(ag) }
                    })
                    actRow.addView(MaterialButton(
                        this@MainActivity,
                        null,
                        com.google.android.material.R.attr.materialButtonOutlinedStyle,
                    ).apply {
                        text = "Удалить"
                        textSize = 12f
                        cornerRadius = dp(if (expr) 18 else 10)
                        backgroundTintList = ColorStateList.valueOf(Color.TRANSPARENT)
                        val errColor = ContextCompat.getColor(this@MainActivity, R.color.m3_error)
                        strokeColor = ColorStateList.valueOf(Color.argb(110, Color.red(errColor), Color.green(errColor), Color.blue(errColor)))
                        setTextColor(errColor)
                        setOnClickListener {
                            lifecycleScope.launch {
                                ZeroCodeApiClient.deleteAgent(ag.id)
                                refreshAgents()
                            }
                        }
                    })
                    card.addView(actRow)
                    container.addView(card)
                }
            }
        } finally {
            agentsRefreshing = false
        }
    }

    private fun showStartAgentDialog(ag: AgentItem) {
        val input = EditText(this).apply {
            hint = "Опишите задачу для ${ag.name}"
            setPadding(dp(16), dp(14), dp(16), dp(14))
        }
        MaterialAlertDialogBuilder(this)
            .setTitle("Запуск ${ag.name}")
            .setView(input)
            .setPositiveButton("Старт") { _, _ ->
                val task = input.text.toString().trim()
                if (task.isNotEmpty()) {
                    lifecycleScope.launch {
                        ZeroCodeApiClient.startAgent(ag.id, task, selectedModelId)
                        refreshAgents()
                    }
                }
            }
            .setNegativeButton("Отмена", null)
            .show()
    }

    private suspend fun refreshTradeplace() {
        if (tradeplaceRefreshing) return
        tradeplaceRefreshing = true
        try {
            val (entries, files) = ZeroCodeApiClient.listTradeplace()
            withContext(Dispatchers.Main) {
                if (isFinishing || isDestroyed) return@withContext
                val sig = entries.joinToString("\u0002") { "${it.id}\u0001${it.key}\u0001${it.value}\u0001${it.author}" } +
                    "\u0003" + files.joinToString("\u0001")
                val container = binding.tradeplaceList
                if (sig == tradeplaceSig && container.childCount > 0) return@withContext
                tradeplaceSig = sig
                container.removeAllViews()
                if (entries.isEmpty() && files.isEmpty()) {
                    container.addView(emptyCard("В Tradeplace пока пусто. Агенты будут публиковать сюда общий контекст и файлы."))
                    return@withContext
                }
                val pal = activePalette ?: ThemeManager.getActivePalette(this@MainActivity)
                val expr = ThemeManager.isExpressive(this@MainActivity)
                for (e in entries) {
                    val card = LinearLayout(this@MainActivity).apply {
                        orientation = LinearLayout.VERTICAL
                        background = makeThemedCardBg(pal, expr)
                        setPadding(dp(16), dp(12), dp(16), dp(12))
                        layoutParams = LinearLayout.LayoutParams(
                            ViewGroup.LayoutParams.MATCH_PARENT,
                            ViewGroup.LayoutParams.WRAP_CONTENT,
                        ).apply { bottomMargin = dp(10) }
                    }
                    card.addView(TextView(this@MainActivity).apply {
                        text = "${e.key} · ${e.author}"
                        setTextColor(pal.primary)
                        textSize = 12.5f
                        setTypeface(null, Typeface.BOLD)
                    })
                    card.addView(TextView(this@MainActivity).apply {
                        text = e.value
                        setTextColor(pal.text)
                        textSize = 13.5f
                        setPadding(0, dp(4), 0, 0)
                    })
                    container.addView(card)
                }
                for (fname in files) {
                    container.addView(TextView(this@MainActivity).apply {
                        text = fname
                        background = makeThemedPillBg(pal)
                        setTextColor(pal.onSecondaryContainer)
                        setPadding(dp(14), dp(8), dp(14), dp(8))
                        layoutParams = LinearLayout.LayoutParams(
                            ViewGroup.LayoutParams.MATCH_PARENT,
                            ViewGroup.LayoutParams.WRAP_CONTENT,
                        ).apply { bottomMargin = dp(6) }
                    })
                }
            }
        } finally {
            tradeplaceRefreshing = false
        }
    }

    private fun showAddTradeplaceDialog() {
        val box = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(18), dp(8), dp(18), dp(4))
        }
        val keyIn = EditText(this).apply { hint = "Ключ (например, ТЗ)" }
        val valIn = EditText(this).apply { hint = "Текст заметки" }
        box.addView(keyIn)
        box.addView(valIn)
        MaterialAlertDialogBuilder(this)
            .setTitle("Новая запись")
            .setView(box)
            .setPositiveButton("Сохранить") { _, _ ->
                val k = keyIn.text.toString().trim()
                val v = valIn.text.toString().trim()
                if (k.isNotEmpty() && v.isNotEmpty()) {
                    lifecycleScope.launch {
                        ZeroCodeApiClient.addTradeplaceContext(k, v)
                        refreshTradeplace()
                    }
                }
            }
            .setNegativeButton("Отмена", null)
            .show()
    }

    private fun importSkillFromUri(uri: Uri) {
        lifecycleScope.launch(Dispatchers.IO) {
            try {
                var fileName = "skill.md"
                contentResolver.query(uri, null, null, null, null)?.use { c ->
                    val idx = c.getColumnIndex(android.provider.OpenableColumns.DISPLAY_NAME)
                    if (idx >= 0 && c.moveToFirst()) {
                        fileName = c.getString(idx) ?: fileName
                    }
                }
                val text = contentResolver.openInputStream(uri)
                    ?.bufferedReader(Charsets.UTF_8)
                    ?.use { it.readText() }
                    .orEmpty()
                if (text.isBlank()) {
                    withContext(Dispatchers.Main) {
                        Toast.makeText(this@MainActivity, "Файл пуст", Toast.LENGTH_SHORT).show()
                    }
                    return@launch
                }
                val ok = ZeroCodeApiClient.uploadSkillFile(fileName, text)
                withContext(Dispatchers.Main) {
                    if (ok) {
                        Toast.makeText(this@MainActivity, "Skill загружен: $fileName", Toast.LENGTH_SHORT).show()
                        lifecycleScope.launch { refreshSkills() }
                    } else {
                        Toast.makeText(this@MainActivity, "Не удалось загрузить skill", Toast.LENGTH_SHORT).show()
                    }
                }
            } catch (e: Throwable) {
                withContext(Dispatchers.Main) {
                    Toast.makeText(this@MainActivity, "Ошибка чтения файла: ${e.message}", Toast.LENGTH_SHORT).show()
                }
            }
        }
    }

    private suspend fun refreshSkills() {
        if (skillsRefreshing) return
        skillsRefreshing = true
        try {
            val (skills, autoSkill) = ZeroCodeApiClient.getSkillsAndAutoSkill()
            withContext(Dispatchers.Main) {
                if (isFinishing || isDestroyed) return@withContext
                binding.switchAutoSkill.isChecked = autoSkill
                val sig = (if (autoSkill) "1" else "0") + "\u0003" + skills.joinToString("\u0002") {
                    "${it.id}\u0001${it.name}\u0001${it.description}\u0001${it.path}\u0001${it.enabled}"
                }
                val container = binding.skillsList
                if (sig == skillsSig && container.childCount > 0) return@withContext
                skillsSig = sig
                container.removeAllViews()
                if (skills.isEmpty()) {
                    container.addView(TextView(this@MainActivity).apply {
                        text = "Пока нет файлов skill'ов. Загрузите .md файл или включите Auto-skill."
                        setTextColor(ContextCompat.getColor(this@MainActivity, R.color.m3_text_muted))
                        textSize = 12.5f
                    })
                    return@withContext
                }
                for (sk in skills) {
                    val row = LinearLayout(this@MainActivity).apply {
                        orientation = LinearLayout.HORIZONTAL
                        gravity = Gravity.CENTER_VERTICAL
                        background = ContextCompat.getDrawable(this@MainActivity, R.drawable.bg_pill)
                        setPadding(dp(12), dp(8), dp(8), dp(8))
                        layoutParams = LinearLayout.LayoutParams(
                            ViewGroup.LayoutParams.MATCH_PARENT,
                            ViewGroup.LayoutParams.WRAP_CONTENT,
                        ).apply { bottomMargin = dp(8) }
                    }
                    val info = LinearLayout(this@MainActivity).apply {
                        orientation = LinearLayout.VERTICAL
                        layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
                    }
                    info.addView(TextView(this@MainActivity).apply {
                        text = sk.name
                        setTextColor(ContextCompat.getColor(this@MainActivity, R.color.m3_text))
                        textSize = 13.5f
                        setTypeface(null, Typeface.BOLD)
                    })
                    if (sk.description.isNotBlank()) {
                        info.addView(TextView(this@MainActivity).apply {
                            text = sk.description
                            setTextColor(ContextCompat.getColor(this@MainActivity, R.color.m3_text_secondary))
                            textSize = 11.5f
                            maxLines = 2
                        })
                    }
                    row.addView(info)

                    val sw = com.google.android.material.materialswitch.MaterialSwitch(this@MainActivity).apply {
                        isChecked = sk.enabled
                        setOnClickListener {
                            val target = isChecked
                            lifecycleScope.launch {
                                ZeroCodeApiClient.toggleSkill(sk.id, target)
                            }
                        }
                    }
                    row.addView(sw)

                    val del = MaterialButton(
                        this@MainActivity,
                        null,
                        com.google.android.material.R.attr.materialButtonOutlinedStyle,
                    ).apply {
                        text = "×"
                        minWidth = dp(36)
                        minimumWidth = dp(36)
                        setPadding(dp(6), 0, dp(6), 0)
                        cornerRadius = dp(18)
                        setTextColor(ContextCompat.getColor(this@MainActivity, R.color.m3_error))
                        setOnClickListener {
                            lifecycleScope.launch {
                                ZeroCodeApiClient.deleteSkill(sk.id)
                                refreshSkills()
                            }
                        }
                    }
                    row.addView(del)
                    container.addView(row)
                }
            }
        } finally {
            skillsRefreshing = false
        }
    }

    private fun showSessionsDialog() {
        lifecycleScope.launch {
            val sessions = ZeroCodeApiClient.listSessions()
            withContext(Dispatchers.Main) {
                if (isFinishing || isDestroyed) return@withContext
                if (sessions.isEmpty()) {
                    MaterialAlertDialogBuilder(this@MainActivity)
                        .setTitle("Чаты (сессии)")
                        .setMessage("Пока нет сохранённых сессий.")
                        .setPositiveButton("Новый чат") { _, _ ->
                            if (isStreaming) stopStream()
                            currentSessionId = null
                            messages.clear()
                            renderMessages()
                        }
                        .setNegativeButton("Закрыть", null)
                        .show()
                    return@withContext
                }
                val titles = sessions.map { it.title }.toTypedArray()
                MaterialAlertDialogBuilder(this@MainActivity)
                    .setTitle("Чаты (сессии)")
                    .setItems(titles) { _, idx ->
                        val chosen = sessions[idx]
                        lifecycleScope.launch {
                            currentSessionId = chosen.id
                            val loaded = ZeroCodeApiClient.loadMessages(chosen.id)
                            messages.clear()
                            messages.addAll(loaded)
                            renderMessages()
                        }
                    }
                    .setPositiveButton("Новый чат") { _, _ ->
                        if (isStreaming) stopStream()
                        currentSessionId = null
                        messages.clear()
                        renderMessages()
                    }
                    .setNegativeButton("Закрыть", null)
                    .show()
            }
        }
    }

    private fun showAgentEditorDialog(existing: AgentItem?) {
        val box = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(18), dp(8), dp(18), dp(4))
        }
        val nameIn = EditText(this).apply {
            hint = "Имя агента"
            setText(existing?.name.orEmpty())
        }
        val roleIn = EditText(this).apply {
            hint = "Роль (например, Coder)"
            setText(existing?.role.orEmpty())
        }
        val modelIn = EditText(this).apply {
            hint = "Модель (пусто = по умолчанию)"
            setText(existing?.model.orEmpty())
        }
        val promptIn = EditText(this).apply {
            hint = "Свой системный промпт агента"
            minLines = 3
            maxLines = 6
            setText(existing?.systemPrompt.orEmpty())
        }
        box.addView(nameIn)
        box.addView(roleIn)
        box.addView(modelIn)
        box.addView(promptIn)

        MaterialAlertDialogBuilder(this)
            .setTitle(if (existing == null) "Новый агент" else "Изменить ${existing.name}")
            .setView(box)
            .setPositiveButton("Сохранить") { _, _ ->
                val name = nameIn.text.toString().trim().ifBlank { "Agent" }
                val role = roleIn.text.toString().trim().ifBlank { "Ассистент" }
                val model = modelIn.text.toString().trim()
                val prompt = promptIn.text.toString().trim()
                lifecycleScope.launch {
                    val ok = if (existing == null) {
                        ZeroCodeApiClient.createAgent(name, role, prompt, model)
                    } else {
                        ZeroCodeApiClient.updateAgent(existing.id, name, role, prompt, model)
                    }
                    Toast.makeText(
                        this@MainActivity,
                        if (ok) "Сохранено" else "Ошибка сохранения агента",
                        Toast.LENGTH_SHORT,
                    ).show()
                    refreshAgents()
                }
            }
            .setNegativeButton("Отмена", null)
            .show()
    }

    private fun showAddApiModelDialog() {
        val box = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(18), dp(8), dp(18), dp(4))
        }
        val epIn = EditText(this).apply { hint = "Endpoint URL (https://.../v1)" }
        val keyIn = EditText(this).apply { hint = "API Key" }
        val mdlIn = EditText(this).apply { hint = "Model ID (например, gpt-4o-mini)" }
        box.addView(epIn)
        box.addView(keyIn)
        box.addView(mdlIn)

        MaterialAlertDialogBuilder(this)
            .setTitle("Добавить API-модель")
            .setView(box)
            .setPositiveButton("Добавить") { _, _ ->
                val ep = epIn.text.toString().trim()
                val key = keyIn.text.toString().trim()
                val mdl = mdlIn.text.toString().trim()
                if (ep.isNotEmpty() && mdl.isNotEmpty()) {
                    lifecycleScope.launch {
                        val ok = ZeroCodeApiClient.addCustomModel(ep, key, mdl)
                        if (ok) {
                            models = ZeroCodeApiClient.listModels()
                            refreshCustomModels()
                            Toast.makeText(this@MainActivity, "API-модель добавлена", Toast.LENGTH_SHORT).show()
                        } else {
                            Toast.makeText(this@MainActivity, "Ошибка добавления (проверьте URL)", Toast.LENGTH_SHORT).show()
                        }
                    }
                }
            }
            .setNegativeButton("Отмена", null)
            .show()
    }

    private suspend fun refreshCustomModels() {
        if (customModelsRefreshing) return
        customModelsRefreshing = true
        try {
            val items = ZeroCodeApiClient.listCustomModels()
            withContext(Dispatchers.Main) {
                if (isFinishing || isDestroyed) return@withContext
                val sig = items.joinToString("\u0002") { "${it.id}\u0001${it.endpoint}\u0001${it.model}" }
                val container = binding.apiModelsList
                if (sig == customModelsSig && container.childCount > 0) return@withContext
                customModelsSig = sig
                container.removeAllViews()
                if (items.isEmpty()) {
                    container.addView(TextView(this@MainActivity).apply {
                        text = "Пока нет подключённых API-моделей."
                        setTextColor(ContextCompat.getColor(this@MainActivity, R.color.m3_text_muted))
                        textSize = 12.5f
                    })
                    return@withContext
                }
                for (cm in items) {
                    val row = LinearLayout(this@MainActivity).apply {
                        orientation = LinearLayout.HORIZONTAL
                        gravity = Gravity.CENTER_VERTICAL
                        background = ContextCompat.getDrawable(this@MainActivity, R.drawable.bg_pill)
                        setPadding(dp(12), dp(8), dp(8), dp(8))
                        layoutParams = LinearLayout.LayoutParams(
                            ViewGroup.LayoutParams.MATCH_PARENT,
                            ViewGroup.LayoutParams.WRAP_CONTENT,
                        ).apply { bottomMargin = dp(8) }
                    }
                    val info = LinearLayout(this@MainActivity).apply {
                        orientation = LinearLayout.VERTICAL
                        layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
                    }
                    info.addView(TextView(this@MainActivity).apply {
                        text = cm.model
                        setTextColor(ContextCompat.getColor(this@MainActivity, R.color.m3_text))
                        textSize = 13.5f
                        setTypeface(null, Typeface.BOLD)
                    })
                    info.addView(TextView(this@MainActivity).apply {
                        text = cm.endpoint
                        setTextColor(ContextCompat.getColor(this@MainActivity, R.color.m3_text_muted))
                        textSize = 11f
                        maxLines = 1
                    })
                    row.addView(info)
                    row.addView(MaterialButton(
                        this@MainActivity,
                        null,
                        com.google.android.material.R.attr.materialButtonOutlinedStyle,
                    ).apply {
                        text = "×"
                        minWidth = dp(36)
                        minimumWidth = dp(36)
                        setPadding(dp(6), 0, dp(6), 0)
                        cornerRadius = dp(18)
                        setTextColor(ContextCompat.getColor(this@MainActivity, R.color.m3_error))
                        setOnClickListener {
                            lifecycleScope.launch {
                                ZeroCodeApiClient.deleteCustomModel(cm.id)
                                models = ZeroCodeApiClient.listModels()
                                refreshCustomModels()
                            }
                        }
                    })
                    container.addView(row)
                }
            }
        } finally {
            customModelsRefreshing = false
        }
    }

    private fun showAddMcpDialog() {
        val box = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(18), dp(8), dp(18), dp(4))
        }
        val nameIn = EditText(this).apply { hint = "Название MCP-сервера" }
        val urlIn = EditText(this).apply { hint = "URL (http:// или https://)" }
        val keyIn = EditText(this).apply { hint = "API Key (необязательно)" }
        box.addView(nameIn)
        box.addView(urlIn)
        box.addView(keyIn)

        MaterialAlertDialogBuilder(this)
            .setTitle("Добавить MCP-сервер")
            .setView(box)
            .setPositiveButton("Сохранить") { _, _ ->
                val url = urlIn.text.toString().trim()
                if (url.isNotEmpty()) {
                    lifecycleScope.launch {
                        val ok = ZeroCodeApiClient.addMcpServer(
                            nameIn.text.toString().trim(),
                            url,
                            keyIn.text.toString().trim(),
                        )
                        if (ok) refreshMcp()
                        Toast.makeText(
                            this@MainActivity,
                            if (ok) "MCP добавлен" else "Ошибка добавления MCP",
                            Toast.LENGTH_SHORT,
                        ).show()
                    }
                }
            }
            .setNegativeButton("Отмена", null)
            .show()
    }

    private suspend fun refreshMcp() {
        if (mcpRefreshing) return
        mcpRefreshing = true
        try {
            val items = ZeroCodeApiClient.listMcpServers()
            withContext(Dispatchers.Main) {
                if (isFinishing || isDestroyed) return@withContext
                val sig = items.joinToString("\u0002") { "${it.id}\u0001${it.name}\u0001${it.url}\u0001${it.enabled}" }
                val container = binding.mcpList
                if (sig == mcpSig && container.childCount > 0) return@withContext
                mcpSig = sig
                container.removeAllViews()
                if (items.isEmpty()) {
                    container.addView(TextView(this@MainActivity).apply {
                        text = "Пока нет MCP-серверов."
                        setTextColor(ContextCompat.getColor(this@MainActivity, R.color.m3_text_muted))
                        textSize = 12.5f
                    })
                    return@withContext
                }
                for (m in items) {
                    val row = LinearLayout(this@MainActivity).apply {
                        orientation = LinearLayout.HORIZONTAL
                        gravity = Gravity.CENTER_VERTICAL
                        background = ContextCompat.getDrawable(this@MainActivity, R.drawable.bg_pill)
                        setPadding(dp(12), dp(8), dp(8), dp(8))
                        layoutParams = LinearLayout.LayoutParams(
                            ViewGroup.LayoutParams.MATCH_PARENT,
                            ViewGroup.LayoutParams.WRAP_CONTENT,
                        ).apply { bottomMargin = dp(8) }
                    }
                    val info = LinearLayout(this@MainActivity).apply {
                        orientation = LinearLayout.VERTICAL
                        layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
                    }
                    info.addView(TextView(this@MainActivity).apply {
                        text = m.name
                        setTextColor(ContextCompat.getColor(this@MainActivity, R.color.m3_text))
                        textSize = 13.5f
                        setTypeface(null, Typeface.BOLD)
                    })
                    info.addView(TextView(this@MainActivity).apply {
                        text = m.url
                        setTextColor(ContextCompat.getColor(this@MainActivity, R.color.m3_text_muted))
                        textSize = 11f
                        maxLines = 1
                    })
                    row.addView(info)
                    row.addView(com.google.android.material.materialswitch.MaterialSwitch(this@MainActivity).apply {
                        isChecked = m.enabled
                        setOnClickListener {
                            val target = isChecked
                            lifecycleScope.launch { ZeroCodeApiClient.toggleMcpServer(m.id, target) }
                        }
                    })
                    row.addView(MaterialButton(
                        this@MainActivity,
                        null,
                        com.google.android.material.R.attr.materialButtonOutlinedStyle,
                    ).apply {
                        text = "×"
                        minWidth = dp(36)
                        minimumWidth = dp(36)
                        setPadding(dp(6), 0, dp(6), 0)
                        cornerRadius = dp(18)
                        setTextColor(ContextCompat.getColor(this@MainActivity, R.color.m3_error))
                        setOnClickListener {
                            lifecycleScope.launch {
                                ZeroCodeApiClient.deleteMcpServer(m.id)
                                refreshMcp()
                            }
                        }
                    })
                    container.addView(row)
                }
            }
        } finally {
            mcpRefreshing = false
        }
    }

    private fun showAddPromptDialog() {
        val box = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(18), dp(8), dp(18), dp(4))
        }
        val nameIn = EditText(this).apply { hint = "Название промпта" }
        val textIn = EditText(this).apply {
            hint = "Текст системного промпта"
            minLines = 3
            maxLines = 6
        }
        box.addView(nameIn)
        box.addView(textIn)

        MaterialAlertDialogBuilder(this)
            .setTitle("Новый системный промпт")
            .setView(box)
            .setPositiveButton("Сохранить") { _, _ ->
                val name = nameIn.text.toString().trim()
                val text = textIn.text.toString().trim()
                if (name.isNotEmpty() && text.isNotEmpty()) {
                    lifecycleScope.launch {
                        val ok = ZeroCodeApiClient.addSystemPrompt(name, text)
                        if (ok) refreshPrompts()
                        Toast.makeText(
                            this@MainActivity,
                            if (ok) "Промпт сохранён" else "Ошибка сохранения промпта",
                            Toast.LENGTH_SHORT,
                        ).show()
                    }
                }
            }
            .setNegativeButton("Отмена", null)
            .show()
    }

    private suspend fun refreshPrompts() {
        if (promptsRefreshing) return
        promptsRefreshing = true
        try {
            val items = ZeroCodeApiClient.listSystemPrompts()
            withContext(Dispatchers.Main) {
                if (isFinishing || isDestroyed) return@withContext
                val sig = items.joinToString("\u0002") { "${it.id}\u0001${it.name}\u0001${it.content}\u0001${it.active}" }
                val container = binding.promptsList
                if (sig == promptsSig && container.childCount > 0) return@withContext
                promptsSig = sig
                container.removeAllViews()
                if (items.isEmpty()) {
                    container.addView(TextView(this@MainActivity).apply {
                        text = "Пока нет глобальных системных промптов."
                        setTextColor(ContextCompat.getColor(this@MainActivity, R.color.m3_text_muted))
                        textSize = 12.5f
                    })
                    return@withContext
                }
                for (p in items) {
                    val row = LinearLayout(this@MainActivity).apply {
                        orientation = LinearLayout.HORIZONTAL
                        gravity = Gravity.CENTER_VERTICAL
                        background = ContextCompat.getDrawable(this@MainActivity, R.drawable.bg_pill)
                        setPadding(dp(12), dp(8), dp(8), dp(8))
                        layoutParams = LinearLayout.LayoutParams(
                            ViewGroup.LayoutParams.MATCH_PARENT,
                            ViewGroup.LayoutParams.WRAP_CONTENT,
                        ).apply { bottomMargin = dp(8) }
                    }
                    val info = LinearLayout(this@MainActivity).apply {
                        orientation = LinearLayout.VERTICAL
                        layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
                    }
                    info.addView(TextView(this@MainActivity).apply {
                        text = p.name
                        setTextColor(ContextCompat.getColor(this@MainActivity, R.color.m3_text))
                        textSize = 13.5f
                        setTypeface(null, Typeface.BOLD)
                    })
                    info.addView(TextView(this@MainActivity).apply {
                        text = p.content
                        setTextColor(ContextCompat.getColor(this@MainActivity, R.color.m3_text_secondary))
                        textSize = 11f
                        maxLines = 2
                    })
                    row.addView(info)
                    row.addView(com.google.android.material.materialswitch.MaterialSwitch(this@MainActivity).apply {
                        isChecked = p.active
                        setOnClickListener {
                            val target = isChecked
                            lifecycleScope.launch { ZeroCodeApiClient.toggleSystemPrompt(p.id, target) }
                        }
                    })
                    row.addView(MaterialButton(
                        this@MainActivity,
                        null,
                        com.google.android.material.R.attr.materialButtonOutlinedStyle,
                    ).apply {
                        text = "×"
                        minWidth = dp(36)
                        minimumWidth = dp(36)
                        setPadding(dp(6), 0, dp(6), 0)
                        cornerRadius = dp(18)
                        setTextColor(ContextCompat.getColor(this@MainActivity, R.color.m3_error))
                        setOnClickListener {
                            lifecycleScope.launch {
                                ZeroCodeApiClient.deleteSystemPrompt(p.id)
                                refreshPrompts()
                            }
                        }
                    })
                    container.addView(row)
                }
            }
        } finally {
            promptsRefreshing = false
        }
    }

    private suspend fun refreshSessions() {
        if (sessionsRefreshing) return
        sessionsRefreshing = true
        try {
            val sessions = ZeroCodeApiClient.listSessions()
            withContext(Dispatchers.Main) {
                if (isFinishing || isDestroyed) return@withContext
                val sig = sessions.take(25).joinToString("\u0002") { "${it.id}\u0001${it.title}\u0001${it.updated}" }
                val container = binding.sessionsList
                if (sig == sessionsSig && container.childCount > 0) return@withContext
                sessionsSig = sig
                container.removeAllViews()
                if (sessions.isEmpty()) {
                    container.addView(TextView(this@MainActivity).apply {
                        text = "Пока нет сохранённых сессий."
                        setTextColor(ContextCompat.getColor(this@MainActivity, R.color.m3_text_muted))
                        textSize = 13f
                    })
                    return@withContext
                }
                for (s in sessions.take(25)) {
                    val btn = MaterialButton(
                        this@MainActivity,
                        null,
                        com.google.android.material.R.attr.materialButtonOutlinedStyle,
                    ).apply {
                        text = s.title
                        gravity = Gravity.START or Gravity.CENTER_VERTICAL
                        cornerRadius = dp(18)
                        setTextColor(Color.parseColor("#241E2E"))
                        layoutParams = LinearLayout.LayoutParams(
                            ViewGroup.LayoutParams.MATCH_PARENT,
                            ViewGroup.LayoutParams.WRAP_CONTENT,
                        ).apply { bottomMargin = dp(6) }
                        setOnClickListener {
                            lifecycleScope.launch {
                                currentSessionId = s.id
                                val loaded = ZeroCodeApiClient.loadMessages(s.id)
                                messages.clear()
                                messages.addAll(loaded)
                                renderMessages()
                                binding.bottomNav.selectedItemId = R.id.nav_chat
                            }
                        }
                    }
                    container.addView(btn)
                }
            }
        } finally {
            sessionsRefreshing = false
        }
    }

    private fun emptyCard(text: String): TextView = TextView(this).apply {
        this.text = text
background = makeThemedCardBg(activePalette ?: ThemeManager.getActivePalette(this@MainActivity), ThemeManager.isExpressive(this@MainActivity))
        setTextColor(ContextCompat.getColor(this@MainActivity, R.color.m3_text_secondary))
        textSize = 13.5f
        setPadding(dp(18), dp(20), dp(18), dp(20))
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

    private fun octoDrawableRes(state: OctoState): Int = when (state) {
        OctoState.IDLE -> R.drawable.anim_octo_idle
        OctoState.THINKING -> R.drawable.anim_octo_thinking
        OctoState.CODING -> R.drawable.anim_octo_coding
        OctoState.HAPPY -> R.drawable.anim_octo_happy
    }

    private fun applyOctoAnimation(view: PixelImageView, state: OctoState) {
        view.setImageResource(octoDrawableRes(state))
        val anim = view.drawable as? AnimationDrawable
        view.post { anim?.start() }
    }

    private fun setSetupOctoState(state: OctoState, force: Boolean = false) {
        if (!force && currentSetupOctoState == state) return
        currentSetupOctoState = state
        applyOctoAnimation(binding.setupOcto, state)
    }

    private fun showMascotState(state: OctoState) {
        uiHandler.removeCallbacks(mascotResetRunnable)
        if (state == OctoState.IDLE) {
            currentBarOctoState = OctoState.IDLE
            binding.mascotBar.visibility = View.GONE
            return
        }
        binding.mascotBar.visibility = View.VISIBLE
        if (currentBarOctoState != state) {
            currentBarOctoState = state
            applyOctoAnimation(binding.mascotBarImage, state)
        }
        when (state) {
            OctoState.THINKING -> {
                binding.mascotBarTitle.text = "Thinking.."
                binding.mascotBarTitle.setTextColor(activePalette?.primary ?: ContextCompat.getColor(this, R.color.m3_primary))
                binding.mascotBarSub.text = "ZerOctopus обдумывает задачу"
                binding.mascotShape.morphTo(MaterialShapeView.ShapeKind.COOKIE)
                binding.mascotShape.setGentleSpin(true)
            }
            OctoState.CODING -> {
                binding.mascotBarTitle.text = "Writing code..."
                binding.mascotBarTitle.setTextColor(activePalette?.secondary ?: ContextCompat.getColor(this, R.color.m3_secondary))
                binding.mascotBarSub.text = "ZerOctopus пишет код за ноутбуком"
                binding.mascotShape.morphTo(MaterialShapeView.ShapeKind.HEXAGON)
                binding.mascotShape.setGentleSpin(true)
            }
            OctoState.HAPPY -> {
                binding.mascotBarTitle.text = "Готово!"
                binding.mascotBarTitle.setTextColor(ContextCompat.getColor(this, R.color.m3_success))
                binding.mascotBarSub.text = "ZerOctopus закончил задачу"
                binding.mascotShape.morphTo(MaterialShapeView.ShapeKind.SCALLOP)
                binding.mascotShape.setGentleSpin(false)
                uiHandler.postDelayed(mascotResetRunnable, 3200L)
            }
            OctoState.IDLE -> Unit
        }
    }

    private fun syncTorUi(enabled: Boolean) {
        binding.switchTor.isChecked = enabled
        binding.btnSwapIp.visibility = if (enabled) View.VISIBLE else View.GONE
        if (enabled) {
            binding.torStatusText.text = "Включено. Кнопка Swap IP доступна рядом с выбором модели."
        } else {
            binding.torStatusText.text =
                "Выключено. При включении трафик OpenCode пойдёт через Tor, а рядом с выбором модели появится кнопка Swap IP."
        }
    }

    private fun setupThemeControls() {
        binding.btnStyleExpressive.setOnClickListener {
            ThemeManager.setUiStyle(this, ThemeManager.STYLE_EXPRESSIVE)
            applyCurrentTheme()
            Toast.makeText(this, "Стиль: M3 Expressive", Toast.LENGTH_SHORT).show()
        }
        binding.btnStyleMaterialYou.setOnClickListener {
            ThemeManager.setUiStyle(this, ThemeManager.STYLE_MATERIAL_YOU)
            applyCurrentTheme()
            Toast.makeText(this, "Стиль: Material You", Toast.LENGTH_SHORT).show()
        }
        binding.switchDarkTheme.isChecked = ThemeManager.isDarkMode(this)
        binding.switchDarkTheme.setOnClickListener {
            val dark = binding.switchDarkTheme.isChecked
            ThemeManager.setDarkMode(this, dark)
            applyCurrentTheme()
            Toast.makeText(this, if (dark) "Тёмная тема включена" else "Светлая тема включена", Toast.LENGTH_SHORT).show()
        }
        binding.btnCustomThemeColors.setOnClickListener {
            showCustomThemeDialog()
        }
        binding.switchAutoTheme.isChecked = ThemeManager.isAutoTheme(this)
        binding.sliderBlur.value = ThemeManager.getBlur(this).toFloat()
        binding.sliderDim.value = ThemeManager.getDim(this).toFloat()
        binding.labelBlur.text = "Размытие обоев: ${ThemeManager.getBlur(this)}"
        binding.labelDim.text = "Затемнение обоев: ${ThemeManager.getDim(this)}%"

        binding.btnPickWallpaper.setOnClickListener {
            wallpaperPicker.launch(arrayOf("image/*"))
        }
        binding.btnClearWallpaper.setOnClickListener {
            ThemeManager.clearWallpaper(this)
            binding.switchAutoTheme.isChecked = false
            applyCurrentTheme()
            Toast.makeText(this, "Обои убраны", Toast.LENGTH_SHORT).show()
        }
        binding.switchAutoTheme.setOnClickListener {
            val enabled = binding.switchAutoTheme.isChecked
            if (enabled && !ThemeManager.hasWallpaper(this)) {
                binding.switchAutoTheme.isChecked = false
                Toast.makeText(this, "Сначала выберите обои", Toast.LENGTH_SHORT).show()
                return@setOnClickListener
            }
            if (enabled) {
                ThemeManager.recomputeAutoHueFromSaved(this)
            }
            ThemeManager.setAutoTheme(this, enabled)
            applyCurrentTheme()
            Toast.makeText(
                this,
                if (enabled) "Авто-тема подобрана по обоям" else "Авто-тема выключена",
                Toast.LENGTH_SHORT,
            ).show()
        }
        binding.sliderBlur.addOnChangeListener { _, value, fromUser ->
            if (!fromUser) return@addOnChangeListener
            val blur = value.toInt()
            ThemeManager.setBlur(this, blur)
            binding.labelBlur.text = "Размытие обоев: $blur"
            ThemeManager.applyWallpaperToView(this, binding.themeWallpaper, binding.themeWallpaperDim)
        }
        binding.sliderDim.addOnChangeListener { _, value, fromUser ->
            if (!fromUser) return@addOnChangeListener
            val dim = value.toInt()
            ThemeManager.setDim(this, dim)
            binding.labelDim.text = "Затемнение обоев: $dim%"
            ThemeManager.applyWallpaperToView(this, binding.themeWallpaper, binding.themeWallpaperDim)
        }
        renderThemePresets()
    }

    private fun showCustomThemeDialog() {
        val (curPrimary, curSecondary, curBg) = ThemeManager.getCustomHex(this)
        val colors = intArrayOf(
            try { Color.parseColor(curPrimary) } catch (_: Throwable) { Color.parseColor("#6E56CF") },
            try { Color.parseColor(curSecondary) } catch (_: Throwable) { Color.parseColor("#3E8E7E") },
            try { Color.parseColor(curBg) } catch (_: Throwable) {
                Color.parseColor(if (ThemeManager.isDarkMode(this)) "#14111D" else "#F7F4FB")
            },
        )
        val labels = arrayOf("Акцент", "Вторичный", "Фон")
        var activeIdx = 0

        fun toHex(c: Int): String = String.format("#%06X", 0xFFFFFF and c)

        val pal = activePalette ?: ThemeManager.getActivePalette(this)
        val box = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(16), dp(12), dp(16), dp(6))
        }

        val tabsRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT,
            ).apply { bottomMargin = dp(10) }
        }
        val tabBtns = mutableListOf<MaterialButton>()

        val previewRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT,
            ).apply { topMargin = dp(10) }
        }
        val swatchViews = mutableListOf<View>()
        val hexLabel = TextView(this).apply {
            textSize = 13f
            setTypeface(Typeface.MONOSPACE, Typeface.BOLD)
            setTextColor(pal.text)
            layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f).apply {
                marginStart = dp(10)
            }
        }

        val picker = ColorPickerView(this).apply {
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT,
            )
        }

        fun refreshUi() {
            for (i in 0..2) {
                val sel = i == activeIdx
                tabBtns[i].backgroundTintList = ColorStateList.valueOf(
                    if (sel) pal.primary else pal.surfaceContainer,
                )
                tabBtns[i].setTextColor(if (sel) pal.onPrimary else pal.text)
                (swatchViews[i].background as? GradientDrawable)?.apply {
                    setColor(colors[i])
                    setStroke(dp(if (sel) 2 else 1), if (sel) pal.primary else Color.argb(60, 128, 128, 128))
                }
            }
            hexLabel.text = "${labels[activeIdx]}: ${toHex(colors[activeIdx])}"
        }

        for (i in 0..2) {
            val btn = MaterialButton(this).apply {
                elevation = 0f
                text = labels[i]
                textSize = 11.5f
                cornerRadius = dp(16)
                insetTop = 0
                insetBottom = 0
                minWidth = 0
                setPadding(dp(6), dp(4), dp(6), dp(4))
                layoutParams = LinearLayout.LayoutParams(0, dp(36), 1f).apply {
                    if (i < 2) marginEnd = dp(6)
                }
                setOnClickListener {
                    activeIdx = i
                    picker.setColor(colors[i])
                    refreshUi()
                }
            }
            tabBtns.add(btn)
            tabsRow.addView(btn)

            val sw = View(this).apply {
                background = GradientDrawable().apply {
                    shape = GradientDrawable.OVAL
                    setColor(colors[i])
                }
                layoutParams = LinearLayout.LayoutParams(dp(28), dp(28)).apply {
                    marginEnd = dp(6)
                }
                setOnClickListener {
                    activeIdx = i
                    picker.setColor(colors[i])
                    refreshUi()
                }
            }
            swatchViews.add(sw)
            previewRow.addView(sw)
        }
        previewRow.addView(hexLabel)

        picker.setColor(colors[0])
        picker.onColorChanged = { c ->
            colors[activeIdx] = c
            refreshUi()
        }
        refreshUi()

        box.addView(tabsRow)
        box.addView(picker)
        box.addView(previewRow)

        MaterialAlertDialogBuilder(this)
            .setTitle("Палитра темы")
            .setView(box)
            .setPositiveButton("Применить") { _, _ ->
                val ok = ThemeManager.setCustomColors(
                    this,
                    toHex(colors[0]),
                    toHex(colors[1]),
                    toHex(colors[2]),
                )
                if (ok) {
                    binding.switchAutoTheme.isChecked = false
                    applyCurrentTheme()
                    Toast.makeText(this, "Своя палитра применена", Toast.LENGTH_SHORT).show()
                }
            }
            .setNegativeButton("Отмена", null)
            .show()
    }

    private fun renderThemePresets() {
        val row = binding.themePresetsRow
        row.removeAllViews()
        val activeId = ThemeManager.getActivePalette(this).id
        for (preset in ThemeManager.getPresets(ThemeManager.isDarkMode(this))) {
            val isSelected = preset.id == activeId
            val btn = MaterialButton(this).apply {
                elevation = 0f
                text = if (isSelected) "● ${preset.label}" else preset.label
                textSize = 12.5f
                cornerRadius = dp(18)
                insetTop = 0
                insetBottom = 0
                backgroundTintList = ColorStateList.valueOf(
                    if (isSelected) preset.primary else preset.primaryContainer,
                )
                setTextColor(if (isSelected) preset.onPrimary else preset.onPrimaryContainer)
                layoutParams = LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.WRAP_CONTENT,
                    dp(36),
                ).apply { marginEnd = dp(8) }
                setOnClickListener {
                    ThemeManager.setAutoTheme(this@MainActivity, false)
                    ThemeManager.setPresetId(this@MainActivity, preset.id)
                    binding.switchAutoTheme.isChecked = false
                    applyCurrentTheme()
                }
            }
            row.addView(btn)
        }
    }

    private fun importWallpaperFromUri(uri: Uri) {
        lifecycleScope.launch(Dispatchers.IO) {
            val ok = ThemeManager.saveWallpaperFromUri(this@MainActivity, uri)
            withContext(Dispatchers.Main) {
                if (isFinishing || isDestroyed) return@withContext
                if (ok) {
                    applyCurrentTheme()
                    Toast.makeText(
                        this@MainActivity,
                        if (ThemeManager.isAutoTheme(this@MainActivity)) {
                            "Обои и авто-тема применены"
                        } else {
                            "Обои установлены"
                        },
                        Toast.LENGTH_SHORT,
                    ).show()
                } else {
                    Toast.makeText(this@MainActivity, "Не удалось загрузить картинку", Toast.LENGTH_SHORT).show()
                }
            }
        }
    }

    private fun applyCurrentTheme() {
        val pal = ThemeManager.getActivePalette(this)
        activePalette = pal

        binding.rootFrame.setBackgroundColor(pal.bg)
        ThemeManager.applyWallpaperToView(this, binding.themeWallpaper, binding.themeWallpaperDim)

        val primaryTint = ColorStateList.valueOf(pal.primary)
        val primaryContTint = ColorStateList.valueOf(pal.primaryContainer)
        val secondaryContTint = ColorStateList.valueOf(pal.secondaryContainer)

        binding.btnNewChat.backgroundTintList = primaryContTint
        binding.btnNewChat.iconTint = ColorStateList.valueOf(pal.onPrimaryContainer)

        binding.btnModelChip.backgroundTintList = primaryContTint
        binding.btnModelChip.setTextColor(pal.onPrimaryContainer)

        binding.btnReasoningChip.backgroundTintList = secondaryContTint
        binding.btnReasoningChip.setTextColor(pal.onSecondaryContainer)

        binding.btnSend.backgroundTintList = primaryTint
        binding.btnSend.iconTint = ColorStateList.valueOf(pal.onPrimary)
        binding.btnAttach.backgroundTintList = ColorStateList.valueOf(pal.surfaceContainer)
        binding.btnAttach.iconTint = ColorStateList.valueOf(pal.textSecondary)

        binding.btnCreateAgent.backgroundTintList = primaryContTint
        binding.btnCreateAgent.setTextColor(pal.onPrimaryContainer)
        binding.btnCreateAgent.iconTint = ColorStateList.valueOf(pal.onPrimaryContainer)

        binding.btnAddContext.backgroundTintList = primaryContTint
        binding.btnAddContext.setTextColor(pal.onPrimaryContainer)
        binding.btnAddContext.iconTint = ColorStateList.valueOf(pal.onPrimaryContainer)

        binding.btnImportSkill.backgroundTintList = primaryContTint
        binding.btnImportSkill.setTextColor(pal.onPrimaryContainer)
        binding.btnImportSkill.iconTint = ColorStateList.valueOf(pal.onPrimaryContainer)

        binding.btnPickWallpaper.backgroundTintList = primaryContTint
        binding.btnPickWallpaper.setTextColor(pal.onPrimaryContainer)

        binding.sliderBlur.thumbTintList = primaryTint
        binding.sliderBlur.trackActiveTintList = primaryTint
        binding.sliderBlur.trackInactiveTintList = primaryContTint

        binding.sliderDim.thumbTintList = primaryTint
        binding.sliderDim.trackActiveTintList = primaryTint
        binding.sliderDim.trackInactiveTintList = primaryContTint

        val navBg = if (ThemeManager.hasWallpaper(this)) {
            Color.argb(228, Color.red(pal.surfaceContainer), Color.green(pal.surfaceContainer), Color.blue(pal.surfaceContainer))
        } else {
            pal.surfaceContainer
        }
        binding.bottomNav.setBackgroundColor(navBg)
        val navTint = ColorStateList(
            arrayOf(intArrayOf(android.R.attr.state_checked), intArrayOf()),
            intArrayOf(pal.primary, pal.textSecondary),
        )
        binding.bottomNav.itemIconTintList = navTint
        binding.bottomNav.itemTextColor = navTint

        val expr = ThemeManager.isExpressive(this)
        val chipRadius = dp(if (expr) 19 else 10)
        binding.btnStyleExpressive.cornerRadius = chipRadius
        binding.btnStyleMaterialYou.cornerRadius = chipRadius
        binding.btnStyleExpressive.backgroundTintList = ColorStateList.valueOf(if (expr) pal.primary else pal.surfaceContainer)
        binding.btnStyleExpressive.setTextColor(if (expr) pal.onPrimary else pal.text)
        binding.btnStyleMaterialYou.backgroundTintList = ColorStateList.valueOf(if (!expr) pal.primary else pal.surfaceContainer)
        binding.btnStyleMaterialYou.setTextColor(if (!expr) pal.onPrimary else pal.text)

        binding.btnModelChip.cornerRadius = chipRadius
        binding.btnReasoningChip.cornerRadius = chipRadius
        binding.btnSwapIp.cornerRadius = chipRadius
        binding.btnSessionsSheet.cornerRadius = chipRadius
        binding.btnNewChat.cornerRadius = dp(if (expr) 19 else 11)
        binding.btnSend.cornerRadius = dp(if (expr) 20 else 12)
        binding.btnAttach.cornerRadius = dp(if (expr) 20 else 12)

        binding.composerBar.background = GradientDrawable().apply {
            shape = GradientDrawable.RECTANGLE
            cornerRadius = dp(if (expr) 28 else 16).toFloat()
            setColor(pal.surface)
            setStroke(dp(1), Color.argb(if (expr) 35 else 65, Color.red(pal.primary), Color.green(pal.primary), Color.blue(pal.primary)))
        }
        binding.chatInput.setTextColor(pal.text)
        binding.chatInput.setHintTextColor(pal.textSecondary)

        binding.mascotBar.background = GradientDrawable().apply {
            shape = GradientDrawable.RECTANGLE
            cornerRadius = dp(if (expr) 24 else 12).toFloat()
            setColor(pal.surface)
        }
        binding.mascotBarSub.setTextColor(pal.textSecondary)
        binding.mascotShape.setShapeColor(pal.primaryContainer)
        binding.setupOctoShape.setShapeColor(pal.primaryContainer)
        binding.setupOctoShape.morphTo(
            if (expr) MaterialShapeView.ShapeKind.CLOVER else MaterialShapeView.ShapeKind.SQUIRCLE,
        )
        binding.setupOctoShape.setGentleSpin(expr)

        binding.statusPill.background = GradientDrawable().apply {
            shape = GradientDrawable.RECTANGLE
            cornerRadius = dp(999).toFloat()
            setColor(pal.surfaceContainer)
            setStroke(dp(1), Color.argb(if (pal.isDark) 55 else 24, Color.red(pal.primary), Color.green(pal.primary), Color.blue(pal.primary)))
        }
        binding.statusLabel.setTextColor(pal.text)

        binding.btnSessionsSheet.backgroundTintList = primaryContTint
        binding.btnSessionsSheet.setTextColor(pal.onPrimaryContainer)
        binding.btnSwapIp.backgroundTintList = secondaryContTint
        binding.btnSwapIp.setTextColor(pal.onSecondaryContainer)

        binding.btnCustomThemeColors.backgroundTintList = ColorStateList.valueOf(Color.TRANSPARENT)
        binding.btnCustomThemeColors.setTextColor(pal.primary)
        binding.btnCustomThemeColors.strokeColor = ColorStateList.valueOf(pal.primary)

        binding.btnClearWallpaper.backgroundTintList = ColorStateList.valueOf(Color.TRANSPARENT)
        binding.btnClearWallpaper.setTextColor(pal.text)
        binding.btnClearWallpaper.strokeColor = ColorStateList.valueOf(pal.textSecondary)

        applyThemeRecursively(binding.rootFrame, pal, expr)

        if (ThemeManager.hasWallpaper(this) || pal.isDark) {
            binding.topTitle.setTextColor(Color.WHITE)
            binding.topTitle.setShadowLayer(6f, 0f, 2f, Color.argb(180, 0, 0, 0))
        } else {
            binding.topTitle.setTextColor(pal.text)
            binding.topTitle.setShadowLayer(0f, 0f, 0f, Color.TRANSPARENT)
        }
        window.statusBarColor = pal.bg
        window.navigationBarColor = navBg
        androidx.core.view.WindowInsetsControllerCompat(window, window.decorView).apply {
            isAppearanceLightStatusBars = !pal.isDark
            isAppearanceLightNavigationBars = !pal.isDark
        }
        renderThemePresets()
        renderMessages()
        agentsSig = null
        tradeplaceSig = null
        skillsSig = null
        customModelsSig = null
        mcpSig = null
        promptsSig = null
        sessionsSig = null
        if (currentTab == R.id.nav_agents) lifecycleScope.launch { refreshAgents() }
        if (currentTab == R.id.nav_tradeplace) lifecycleScope.launch { refreshTradeplace() }

    }

    private val themedCardViews = java.util.Collections.newSetFromMap(java.util.WeakHashMap<View, Boolean>())
    private val themedPillViews = java.util.Collections.newSetFromMap(java.util.WeakHashMap<View, Boolean>())

    private fun isCardDrawable(v: View): Boolean {
        if (themedCardViews.contains(v)) return true
        val bg = v.background as? GradientDrawable ?: return false
        val cardCs = ContextCompat.getDrawable(this, R.drawable.bg_card)?.constantState
        if (cardCs != null && bg.constantState == cardCs) return true
        val r = bg.cornerRadius
        if (r >= dp(20).toFloat() && r <= dp(28).toFloat() && v !is MaterialButton && v !is android.widget.EditText) {
            return true
        }
        return false
    }

    private fun isPillDrawable(v: View): Boolean {
        if (themedPillViews.contains(v)) return true
        val bg = v.background as? GradientDrawable ?: return false
        val pillCs = ContextCompat.getDrawable(this, R.drawable.bg_pill)?.constantState
        if (pillCs != null && bg.constantState == pillCs) return true
        return false
    }

    private fun applyThemeRecursively(view: View, pal: ThemePalette, expr: Boolean) {
        if (view === binding.chatList || view === binding.themePresetsRow || view === binding.bottomNav) return
        if (view === binding.themeWallpaper || view === binding.themeWallpaperDim) return
        if (view === binding.composerBar || view === binding.mascotBar || view === binding.statusPill) {
            if (view is ViewGroup) {
                for (i in 0 until view.childCount) {
                    applyThemeRecursively(view.getChildAt(i), pal, expr)
                }
            }
            return
        }

        val hasWallpaper = ThemeManager.hasWallpaper(this)
        if (view !is MaterialButton && view !is android.widget.EditText && view !is androidx.appcompat.widget.SwitchCompat) {
            if (isCardDrawable(view)) {
                themedCardViews.add(view)
                val fill = if (hasWallpaper) {
                    Color.argb(if (pal.isDark) 236 else 242, Color.red(pal.surface), Color.green(pal.surface), Color.blue(pal.surface))
                } else {
                    pal.surface
                }
                view.background = GradientDrawable().apply {
                    shape = GradientDrawable.RECTANGLE
                    cornerRadius = dp(if (expr) 24 else 14).toFloat()
                    setColor(fill)
                    setStroke(
                        dp(1),
                        Color.argb(if (pal.isDark) 46 else 24, Color.red(pal.primary), Color.green(pal.primary), Color.blue(pal.primary)),
                    )
                }
            } else if (isPillDrawable(view)) {
                themedPillViews.add(view)
                view.background = GradientDrawable().apply {
                    shape = GradientDrawable.RECTANGLE
                    cornerRadius = dp(999).toFloat()
                    setColor(pal.surfaceContainer)
                }
            }
        }

        val skipBtn = view === binding.btnSend || view === binding.btnAttach ||
            view === binding.btnStyleExpressive || view === binding.btnStyleMaterialYou ||
            view === binding.btnCustomThemeColors || view === binding.btnClearWallpaper ||
            view === binding.btnModelChip || view === binding.btnReasoningChip ||
            view === binding.btnSwapIp || view === binding.btnSessionsSheet ||
            view === binding.btnNewChat || view === binding.btnPickWallpaper ||
            view === binding.btnAddContext || view === binding.btnImportSkill

        if (view is MaterialButton && !skipBtn) {
            if (view.strokeWidth > 0) {
                view.backgroundTintList = ColorStateList.valueOf(Color.TRANSPARENT)
                view.strokeColor = ColorStateList.valueOf(pal.primary)
                view.setTextColor(pal.primary)
                view.iconTint = ColorStateList.valueOf(pal.primary)
            } else {
                view.backgroundTintList = ColorStateList.valueOf(pal.primaryContainer)
                view.setTextColor(pal.onPrimaryContainer)
                view.iconTint = ColorStateList.valueOf(pal.onPrimaryContainer)
            }
            return
        }

        if (view is androidx.appcompat.widget.SwitchCompat) {
            view.setTextColor(pal.text)
            view.thumbTintList = ColorStateList(
                arrayOf(intArrayOf(android.R.attr.state_checked), intArrayOf()),
                intArrayOf(pal.onPrimary, pal.textSecondary),
            )
            view.trackTintList = ColorStateList(
                arrayOf(intArrayOf(android.R.attr.state_checked), intArrayOf()),
                intArrayOf(pal.primary, pal.surfaceContainer),
            )
            return
        }

        if (view is android.widget.EditText) {
            view.setTextColor(pal.text)
            view.setHintTextColor(pal.textSecondary)
            return
        }

        if (view is TextView && view !== binding.topTitle && view !== binding.statusLabel && view !== binding.mascotBarSub && !skipBtn) {
            val sp = view.textSize / resources.displayMetrics.scaledDensity
            val isPrimary = sp >= 13.5f || (view.typeface?.isBold == true)
            view.setTextColor(if (isPrimary) pal.text else pal.textSecondary)
        }

        if (view is ViewGroup) {
            for (i in 0 until view.childCount) {
                applyThemeRecursively(view.getChildAt(i), pal, expr)
            }
        }
    }

    private fun openBatteryOptimizationSettings() {
        try {
            startActivity(
                Intent(Settings.ACTION_REQUEST_IGNORE_BATTERY_OPTIMIZATIONS).apply {
                    data = Uri.parse("package:$packageName")
                },
            )
        } catch (_: Exception) {
            try {
                startActivity(Intent(Settings.ACTION_IGNORE_BATTERY_OPTIMIZATION_SETTINGS))
            } catch (_: Exception) {
            }
        }
    }
}
