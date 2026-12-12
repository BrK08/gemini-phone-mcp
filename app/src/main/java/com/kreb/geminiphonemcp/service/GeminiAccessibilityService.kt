package com.kreb.geminiphonemcp.service

import android.accessibilityservice.AccessibilityService
import android.accessibilityservice.GestureDescription
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.graphics.Path
import android.graphics.Rect
import android.os.Build
import android.os.Bundle
import android.util.DisplayMetrics
import android.view.WindowManager
import android.view.accessibility.AccessibilityEvent
import android.view.accessibility.AccessibilityNodeInfo
import android.widget.Toast
import androidx.core.app.NotificationCompat
import com.kreb.geminiphonemcp.MainActivity
import com.kreb.geminiphonemcp.R
import com.kreb.geminiphonemcp.net.RelaySocketClient
import com.kreb.geminiphonemcp.overlay.ApprovalDecision
import com.kreb.geminiphonemcp.overlay.CursorAnimMode
import com.kreb.geminiphonemcp.overlay.GeminiCursorOverlay
import com.kreb.geminiphonemcp.security.PermissionMode
import com.kreb.geminiphonemcp.security.PrivacyMasker
import com.kreb.geminiphonemcp.security.SecurityConfig
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import org.json.JSONArray
import org.json.JSONObject
import kotlin.math.abs

class GeminiAccessibilityService : AccessibilityService() {

    companion object {
        @Volatile
        var instance: GeminiAccessibilityService? = null

        @Volatile
        var connectionState: String = "disconnected"

        var onStatusListener: ((String) -> Unit)? = null

        private const val CHANNEL_ID = "gemini_mcp_service"
        private const val NOTIF_ID = 4401
    }

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main)
    private lateinit var config: SecurityConfig
    private lateinit var overlay: GeminiCursorOverlay
    private var socketClient: RelaySocketClient? = null
    @Volatile
    private var currentForegroundPkg: String = ""
    @Volatile
    private var lastNonGeminiPkg: String = ""

    override fun onServiceConnected() {
        super.onServiceConnected()
        instance = this
        config = SecurityConfig(this)
        overlay = GeminiCursorOverlay(this) {
            config.remoteEnabled = false
            config.clearTempAllows()
            stopRelay()
            overlay.hide()
            notifyState("stopped_by_killswitch")
        }

        overlay.isMcpPrefixEnabled = { config.autoMcpTagEnabled }
        overlay.onToggleMcpPrefix = { enabled -> config.autoMcpTagEnabled = enabled }
        overlay.onLaunchNativeGeminiVoice = { launchNativeGeminiOverlay() }
        overlay.onRunQuickDemo = { runVisualDemo() }
        overlay.onSendToOfficialGemini = { prompt, prependMcp ->
            scope.launch {
                relayPromptToOfficialGemini(prompt, prependMcp)
            }
        }

        startForegroundPersistent()
        if (config.chatBubbleEnabled) {
            overlay.showChatBubble()
        }
        if (config.remoteEnabled) {
            startRelay()
        }
    }

    override fun onAccessibilityEvent(event: AccessibilityEvent?) {
        val pkg = event?.packageName?.toString()
        if (!pkg.isNullOrBlank() && pkg != packageName) {
            currentForegroundPkg = pkg
            if (!isGeminiPackage(pkg) && !isLauncherPackage(pkg)) {
                lastNonGeminiPkg = pkg
            }
        }
        if (event?.eventType == AccessibilityEvent.TYPE_VIEW_CLICKED && isGeminiPackage(pkg)) {
            val nodeText = event.text?.joinToString(" ")?.lowercase().orEmpty()
            val descText = event.contentDescription?.toString()?.lowercase().orEmpty()
            val combined = "$nodeText $descText"
            if (combined.contains("izin ver") || combined.contains("allow")) {
                scope.launch {
                    delay(320L)
                    returnToPreviousAppIfNeeded()
                }
            }
        }
    }

    private fun isGeminiPackage(pkg: String?): Boolean {
        if (pkg.isNullOrBlank()) return false
        return pkg == "com.google.android.apps.bard" || pkg == "com.google.android.googlequicksearchbox"
    }

    private suspend fun returnToPreviousAppIfNeeded() {
        val target = lastNonGeminiPkg
        if (target.isBlank() || target == packageName || isGeminiPackage(target)) return
        val cur = rootInActiveWindow?.packageName?.toString() ?: currentForegroundPkg
        if (isGeminiPackage(cur)) {
            val intent = packageManager.getLaunchIntentForPackage(target)
            if (intent != null) {
                intent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_REORDER_TO_FRONT)
                try {
                    startActivity(intent)
                    delay(450L)
                } catch (_: Exception) {}
            }
        }
    }

    override fun onInterrupt() {}

    override fun onDestroy() {
        super.onDestroy()
        stopRelay()
        if (::overlay.isInitialized) {
            overlay.hideChatBubble()
            overlay.hide()
        }
        scope.cancel()
        instance = null
    }

    fun refreshChatBubbleState() {
        if (!::overlay.isInitialized) return
        if (config.chatBubbleEnabled) {
            overlay.showChatBubble()
        } else {
            overlay.hideChatBubble()
        }
    }

    fun openQuickGeminiBar() {
        if (!::overlay.isInitialized) return
        overlay.showChatBubble()
        overlay.openQuickBar()
    }

    fun startRelay() {
        config.remoteEnabled = true
        if (socketClient == null) {
            socketClient = RelaySocketClient(
                config = config,
                onStateChanged = { state ->
                    notifyState(state)
                    if (state == "connected") {
                        overlay.show()
                        overlay.setStatus("Gemini Bağlı", CursorAnimMode.IDLE)
                    }
                },
                onCommand = { reqId, cmd, args ->
                    scope.launch {
                        val result = handleCommand(cmd, args)
                        socketClient?.sendResponse(reqId, result)
                    }
                }
            )
        }
        socketClient?.start()
    }

    fun stopRelay() {
        socketClient?.stop()
        if (::overlay.isInitialized) overlay.hide()
        notifyState("disconnected")
    }

    private fun launchNativeGeminiOverlay() {
        val intents = listOf(
            Intent(Intent.ACTION_VOICE_COMMAND).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK),
            Intent(Intent.ACTION_ASSIST).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        )
        for (intent in intents) {
            try {
                startActivity(intent)
                return
            } catch (_: Exception) {}
        }
        launchOfficialGeminiApp()
    }

    private fun launchOfficialGeminiApp(): Boolean {
        val candidates = listOf(
            "com.google.android.apps.bard",
            "com.google.android.googlequicksearchbox"
        )
        for (pkg in candidates) {
            val intent = packageManager.getLaunchIntentForPackage(pkg)
            if (intent != null) {
                intent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                startActivity(intent)
                return true
            }
        }
        return try {
            startActivity(Intent(Intent.ACTION_ASSIST).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
            true
        } catch (_: Exception) {
            false
        }
    }

    private suspend fun relayPromptToOfficialGemini(rawPrompt: String, prependMcp: Boolean) {
        val finalPrompt = if (prependMcp && !rawPrompt.startsWith("@")) {
            "@Gemini Phone Mcp $rawPrompt"
        } else {
            rawPrompt
        }

        try {
            val cm = getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
            cm.setPrimaryClip(ClipData.newPlainText("gemini_prompt", finalPrompt))
        } catch (_: Exception) {}

        overlay.show()
        overlay.setStatus("Gemini açılıyor", CursorAnimMode.SCANNING)

        if (!launchOfficialGeminiApp()) {
            Toast.makeText(this, "Gemini uygulaması bulunamadı.", Toast.LENGTH_SHORT).show()
            overlay.setStatus("Gemini Bağlı", CursorAnimMode.IDLE)
            return
        }

        var inputNode: AccessibilityNodeInfo? = null
        var tappedPromptTrigger = false

        for (attempt in 0 until 15) {
            delay(320)
            val root = rootInActiveWindow ?: continue
            val pkg = root.packageName?.toString().orEmpty()
            if (isGeminiPackage(pkg)) {
                val editable = findFirstEditable(root)
                if (editable != null) {
                    inputNode = editable
                    root.recycle()
                    break
                }
                if (!tappedPromptTrigger && attempt >= 2) {
                    val promptLabelRect = findTextRect(root, listOf("gemini'a sorun", "ask gemini", "gemini'ye sor"))
                    if (promptLabelRect != null) {
                        tappedPromptTrigger = true
                        val cx = (promptLabelRect.left + promptLabelRect.right) / 2f
                        val cy = (promptLabelRect.top + promptLabelRect.bottom) / 2f
                        overlay.playTapPulse(cx, cy, "Giriş alanı açılıyor")
                        delay(340)
                        performTapGesture(cx, cy, 65L)
                    }
                }
            }
            root.recycle()
        }

        if (inputNode == null) {
            Toast.makeText(this, "Komut panoya kopyalandı, Gemini'ye yapıştırabilirsin.", Toast.LENGTH_SHORT).show()
            overlay.enterThinking()
            return
        }

        val inputRect = Rect()
        inputNode.getBoundsInScreen(inputRect)
        val ix = (inputRect.left + inputRect.right) / 2f
        val iy = (inputRect.top + inputRect.bottom) / 2f
        overlay.playTyping(ix, iy, "Komut aktarılıyor")

        val args = Bundle().apply {
            putCharSequence(AccessibilityNodeInfo.ACTION_ARGUMENT_SET_TEXT_CHARSEQUENCE, finalPrompt)
        }
        var setOk = inputNode.performAction(AccessibilityNodeInfo.ACTION_SET_TEXT, args)
        if (!setOk) {
            inputNode.performAction(AccessibilityNodeInfo.ACTION_FOCUS)
            delay(160)
            setOk = inputNode.performAction(AccessibilityNodeInfo.ACTION_PASTE)
        }
        inputNode.recycle()

        if (!setOk) {
            Toast.makeText(this, "Komut panoya kopyalandı.", Toast.LENGTH_SHORT).show()
            overlay.enterThinking()
            return
        }

        delay(450)
        val rootAfter = rootInActiveWindow
        val sendRect = rootAfter?.let {
            findClickableRectByKeywords(it, listOf("gönder", "gonder", "send", "ilet", "submit"))
        }
        rootAfter?.recycle()

        if (sendRect != null) {
            val sx = (sendRect.left + sendRect.right) / 2f
            val sy = (sendRect.top + sendRect.bottom) / 2f
            overlay.playTapPulse(sx, sy, "Gönderiliyor")
            delay(380)
            performTapGesture(sx, sy, 65L)
        } else {
            val rootIme = rootInActiveWindow
            val focused = rootIme?.findFocus(AccessibilityNodeInfo.FOCUS_INPUT)
            if (focused != null && Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
                focused.performAction(AccessibilityNodeInfo.AccessibilityAction.ACTION_IME_ENTER.id)
                focused.recycle()
            }
            rootIme?.recycle()
        }

        delay(480L)
        returnToPreviousAppIfNeeded()
        overlay.enterThinking()
    }

    private fun findTextRect(node: AccessibilityNodeInfo?, keywords: List<String>): Rect? {
        if (node == null || !node.isVisibleToUser) return null
        val t = node.text?.toString()?.lowercase().orEmpty()
        val d = node.contentDescription?.toString()?.lowercase().orEmpty()
        if (keywords.any { t.contains(it) || d.contains(it) }) {
            val r = Rect()
            node.getBoundsInScreen(r)
            if (r.width() > 20 && r.height() > 20) return r
        }
        for (i in 0 until node.childCount) {
            val c = node.getChild(i)
            val res = findTextRect(c, keywords)
            c?.recycle()
            if (res != null) return res
        }
        return null
    }

    private fun findClickableRectByKeywords(node: AccessibilityNodeInfo?, keywords: List<String>): Rect? {
        if (node == null || !node.isVisibleToUser) return null
        val t = node.text?.toString()?.lowercase().orEmpty()
        val d = node.contentDescription?.toString()?.lowercase().orEmpty()
        if (node.isClickable && keywords.any { t.contains(it) || d.contains(it) }) {
            val r = Rect()
            node.getBoundsInScreen(r)
            if (r.width() > 16 && r.height() > 16) return r
        }
        for (i in 0 until node.childCount) {
            val c = node.getChild(i)
            val res = findClickableRectByKeywords(c, keywords)
            c?.recycle()
            if (res != null) return res
        }
        return null
    }

    fun runVisualDemo() {
        if (!::overlay.isInitialized) return
        scope.launch {
            val (w, h) = getScreenSize()
            overlay.show()

            overlay.playScanning("Ekran taranıyor")
            delay(1400)

            overlay.enterThinking()
            delay(1400)

            overlay.playTapPulse(w * 0.30f, h * 0.36f, "Dokunuluyor")
            delay(1300)

            overlay.playSwipe(w * 0.50f, h * 0.72f, w * 0.50f, h * 0.30f, 850L, "Aşağı kaydırılıyor")
            delay(1650)

            overlay.playLongPress(w * 0.68f, h * 0.44f, 950L, "Basılı tutuluyor")
            delay(1500)

            overlay.playTyping(w * 0.46f, h * 0.58f, "Metin yazılıyor")
            delay(1300)

            overlay.showTaskSummary("Demo tamamlandı: Tarama, dokunma, kaydırma ve yazma test edildi.")
        }
    }

    private fun notifyState(state: String) {
        connectionState = state
        onStatusListener?.invoke(state)
        updateNotification(state)
    }

    private fun startForegroundPersistent() {
        val nm = getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            val ch = NotificationChannel(
                CHANNEL_ID,
                "Gemini Phone MCP Bağlantısı",
                NotificationManager.IMPORTANCE_LOW
            )
            nm.createNotificationChannel(ch)
        }
        val notif = buildNotification("hazır")
        try {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
                startForeground(NOTIF_ID, notif, ServiceInfo.FOREGROUND_SERVICE_TYPE_SPECIAL_USE)
            } else {
                startForeground(NOTIF_ID, notif)
            }
        } catch (_: Exception) {}
    }

    private fun updateNotification(state: String) {
        try {
            val nm = getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
            nm.notify(NOTIF_ID, buildNotification(state))
        } catch (_: Exception) {}
    }

    private fun buildNotification(state: String): Notification {
        val intent = Intent(this, MainActivity::class.java)
        val pi = PendingIntent.getActivity(
            this, 0, intent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )
        val text = when (state) {
            "connected" -> "Gemini bağlı · Mod: ${config.permissionMode.titleTr}"
            "connecting", "reconnecting" -> "Relay sunucusuna bağlanılıyor..."
            "stopped_by_killswitch" -> "Acil durdurma ile bağlantı kesildi"
            else -> "Beklemede · Bağlantı kapalı"
        }
        return NotificationCompat.Builder(this, CHANNEL_ID)
            .setSmallIcon(R.drawable.ic_notif_sparkle)
            .setContentTitle("Gemini Phone MCP")
            .setContentText(text)
            .setOngoing(true)
            .setContentIntent(pi)
            .build()
    }

    private suspend fun handleCommand(cmd: String, args: JSONObject): JSONObject {
        if (!config.remoteEnabled) {
            return errorJson("Uzaktan kontrol kullanıcı tarafından durduruldu.")
        }

        overlay.dismissSummaryAfterTap()

        val activePkg = rootInActiveWindow?.packageName?.toString() ?: currentForegroundPkg
        val isProtected = config.isProtectedApp(activePkg)
        val isSettings = config.isSystemSettingsApp(activePkg)
        val mode = config.permissionMode

        return when (cmd) {
            "get_device_status" -> {
                val (w, h) = getScreenSize()
                JSONObject().apply {
                    put("ok", true)
                    put("device_name", config.deviceName)
                    put("screen_width", w)
                    put("screen_height", h)
                    put("foreground_package", activePkg)
                    put("is_protected_app", isProtected)
                    put("permission_mode", mode.wireName)
                    put("privacy_shield", config.privacyShieldEnabled)
                }
            }

            "get_screen_elements" -> {
                returnToPreviousAppIfNeeded()
                val pkgNow = rootInActiveWindow?.packageName?.toString() ?: currentForegroundPkg
                val protNow = config.isProtectedApp(pkgNow)
                overlay.show()
                overlay.playScanning("Ekran taranıyor", protNow)
                delay(280)
                val includeNonInteractive = args.optBoolean("include_non_interactive", true)
                val tree = captureUiTree(includeNonInteractive, pkgNow, protNow)
                overlay.enterThinking()
                tree
            }

            "tap" -> {
                val x = args.optDouble("x", -1.0).toFloat()
                val y = args.optDouble("y", -1.0).toFloat()
                val label = args.optString("label", "Dokunuluyor")
                if (x < 0f || y < 0f) return errorJson("Geçersiz koordinat.")

                val targetNodeText = findNodeLabelAt(x.toInt(), y.toInt())
                val effectiveLabel = if (targetNodeText.isNotBlank()) "$label ($targetNodeText)" else label

                val approval = checkPermissionAndPrompt(
                    actionType = "tap",
                    targetX = x,
                    targetY = y,
                    activePkg = activePkg,
                    isProtected = isProtected,
                    isSettings = isSettings,
                    actionLabel = effectiveLabel
                )
                if (!approval.allowed) return errorJson(approval.reason)

                overlay.playTapPulse(x, y, label)
                delay(520)
                val ok = performTapGesture(x, y, 70L)
                delay(240)
                overlay.enterThinking()
                JSONObject().apply {
                    put("ok", ok)
                    put("action", "tap")
                    put("x", x.toInt())
                    put("y", y.toInt())
                }
            }

            "long_press" -> {
                val x = args.optDouble("x", -1.0).toFloat()
                val y = args.optDouble("y", -1.0).toFloat()
                val durationMs = args.optLong("duration_ms", 800L).coerceIn(350L, 3000L)
                val label = args.optString("label", "Basılı tutuluyor")
                if (x < 0f || y < 0f) return errorJson("Geçersiz koordinat.")

                val approval = checkPermissionAndPrompt(
                    actionType = "long_press",
                    targetX = x,
                    targetY = y,
                    activePkg = activePkg,
                    isProtected = isProtected,
                    isSettings = isSettings,
                    actionLabel = label
                )
                if (!approval.allowed) return errorJson(approval.reason)

                overlay.playLongPress(x, y, durationMs, label)
                delay(480)
                val ok = performTapGesture(x, y, durationMs)
                overlay.enterThinking()
                JSONObject().apply { put("ok", ok); put("action", "long_press") }
            }

            "swipe" -> {
                val x1 = args.optDouble("x1", -1.0).toFloat()
                val y1 = args.optDouble("y1", -1.0).toFloat()
                val x2 = args.optDouble("x2", -1.0).toFloat()
                val y2 = args.optDouble("y2", -1.0).toFloat()
                val durationMs = args.optLong("duration_ms", 680L).coerceIn(300L, 2000L)
                val dx = x2 - x1
                val dy = y2 - y1
                val autoDirLabel = if (abs(dy) >= abs(dx)) {
                    if (dy < 0) "Aşağı kaydırılıyor" else "Yukarı kaydırılıyor"
                } else {
                    if (dx < 0) "Sola kaydırılıyor" else "Sağa kaydırılıyor"
                }
                val label = args.optString("label", "").ifBlank { autoDirLabel }
                if (x1 < 0f || y1 < 0f || x2 < 0f || y2 < 0f) return errorJson("Geçersiz kaydırma koordinatı.")

                val approval = checkPermissionAndPrompt(
                    actionType = "swipe",
                    targetX = x1,
                    targetY = y1,
                    activePkg = activePkg,
                    isProtected = isProtected,
                    isSettings = isSettings,
                    actionLabel = label
                )
                if (!approval.allowed) return errorJson(approval.reason)

                overlay.playSwipe(x1, y1, x2, y2, durationMs, label)
                delay(480)
                val ok = performSwipeGesture(x1, y1, x2, y2, durationMs)
                delay(240)
                overlay.enterThinking()
                JSONObject().apply { put("ok", ok); put("action", "swipe") }
            }

            "type_text" -> {
                val text = args.optString("text", "")
                val hasCoords = args.has("x") && args.has("y")
                val (w, h) = getScreenSize()
                val tx = if (hasCoords) args.optDouble("x").toFloat() else w * 0.5f
                val ty = if (hasCoords) args.optDouble("y").toFloat() else h * 0.45f
                val clearFirst = args.optBoolean("clear_first", true)
                val submit = args.optBoolean("submit", false)
                val preview = if (text.length > 24) text.take(23) + "…" else text
                val label = args.optString("label", "Yazılıyor: \"$preview\"")

                val approval = checkPermissionAndPrompt(
                    actionType = "type_text",
                    targetX = tx,
                    targetY = ty,
                    activePkg = activePkg,
                    isProtected = isProtected,
                    isSettings = isSettings,
                    actionLabel = label
                )
                if (!approval.allowed) return errorJson(approval.reason)

                if (hasCoords) {
                    overlay.playTapPulse(tx, ty, "Alana odaklanılıyor")
                    delay(420)
                    performTapGesture(tx, ty, 65L)
                    delay(380)
                }
                overlay.playTyping(tx, ty, "Metin yazılıyor")
                delay(240)
                val ok = performUnicodeInput(text, clearFirst, submit)
                delay(220)
                overlay.enterThinking()
                JSONObject().apply { put("ok", ok); put("action", "type_text") }
            }

            "press_system_key" -> {
                val key = args.optString("key", "")
                val (w, h) = getScreenSize()
                val approval = checkPermissionAndPrompt(
                    actionType = "system_key",
                    targetX = w * 0.5f,
                    targetY = h * 0.82f,
                    activePkg = activePkg,
                    isProtected = isProtected,
                    isSettings = isSettings,
                    actionLabel = "Sistem tuşu: $key"
                )
                if (!approval.allowed) return errorJson(approval.reason)

                overlay.setStatus("Tuş: $key", CursorAnimMode.SCANNING)
                val globalAction = when (key) {
                    "back" -> GLOBAL_ACTION_BACK
                    "home" -> GLOBAL_ACTION_HOME
                    "recents" -> GLOBAL_ACTION_RECENTS
                    "notifications" -> GLOBAL_ACTION_NOTIFICATIONS
                    "quick_settings" -> GLOBAL_ACTION_QUICK_SETTINGS
                    else -> return errorJson("Bilinmeyen sistem tuşu: $key")
                }
                val ok = performGlobalAction(globalAction)
                delay(300)
                overlay.enterThinking()
                JSONObject().apply { put("ok", ok); put("key", key) }
            }

            "open_app" -> {
                val query = args.optString("query", "").trim()
                val visualTap = args.optBoolean("visual_tap", config.visualAppTapEnabled)
                if (query.isBlank()) return errorJson("Uygulama adı veya paket adı boş.")
                val match = resolveAppPackage(query)
                    ?: return errorJson("Uygulama bulunamadı: $query")

                val targetProtected = config.isProtectedApp(match.first)
                val targetSettings = config.isSystemSettingsApp(match.first)
                val (w, h) = getScreenSize()
                val approval = checkPermissionAndPrompt(
                    actionType = "open_app",
                    targetX = w * 0.5f,
                    targetY = h * 0.5f,
                    activePkg = match.first,
                    isProtected = targetProtected,
                    isSettings = targetSettings,
                    actionLabel = "Uygulama aç: ${match.second}"
                )
                if (!approval.allowed) return errorJson(approval.reason)

                overlay.show()
                var openedVisually = false
                if (visualTap) {
                    val currentPkg = rootInActiveWindow?.packageName?.toString() ?: currentForegroundPkg
                    if (!isLauncherPackage(currentPkg)) {
                        overlay.setStatus("Ana ekrana dönülüyor", CursorAnimMode.SCANNING)
                        performGlobalAction(GLOBAL_ACTION_HOME)
                        delay(650)
                    }
                    overlay.playScanning("${match.second} aranıyor")
                    var iconCenter = findAppIconOnHomeScreen(match.second, query)

                    if (iconCenter == null) {
                        for (page in 0..1) {
                            overlay.playSwipe(w * 0.16f, h * 0.5f, w * 0.84f, h * 0.5f, 650L, "Sol sayfa taranıyor")
                            delay(420)
                            performSwipeGesture(w * 0.16f, h * 0.5f, w * 0.84f, h * 0.5f, 650L)
                            delay(500)
                            iconCenter = findAppIconOnHomeScreen(match.second, query)
                            if (iconCenter != null) break
                        }
                    }

                    if (iconCenter != null) {
                        overlay.playTapPulse(iconCenter.first, iconCenter.second, "${match.second} açılıyor")
                        delay(520)
                        openedVisually = performTapGesture(iconCenter.first, iconCenter.second, 70L)
                        delay(750)
                    }
                }

                if (!openedVisually) {
                    overlay.setStatus(
                        "Açılıyor: ${match.second}",
                        if (targetProtected) CursorAnimMode.WARNING else CursorAnimMode.SCANNING
                    )
                    val launchIntent = packageManager.getLaunchIntentForPackage(match.first)
                        ?: return errorJson("Uygulama başlatılamıyor: ${match.second}")
                    launchIntent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                    startActivity(launchIntent)
                    delay(800)
                }

                overlay.enterThinking()
                JSONObject().apply {
                    put("ok", true)
                    put("package", match.first)
                    put("app_name", match.second)
                    put("opened_via", if (openedVisually) "visual_tap" else "intent")
                }
            }

            "wait_seconds" -> {
                val secs = args.optDouble("seconds", 1.5).coerceIn(1.0, 5.0)
                val returnScreen = args.optBoolean("return_screen", true)
                overlay.enterThinking()
                delay((secs * 1000).toLong())
                if (returnScreen) {
                    returnToPreviousAppIfNeeded()
                    val pkg = rootInActiveWindow?.packageName?.toString() ?: currentForegroundPkg
                    overlay.playScanning("Ekran taranıyor", config.isProtectedApp(pkg))
                    delay(220)
                    val tree = captureUiTree(true, pkg, config.isProtectedApp(pkg))
                    overlay.enterThinking()
                    tree
                } else {
                    overlay.enterThinking()
                    JSONObject().apply { put("ok", true); put("waited_seconds", secs) }
                }
            }

            else -> errorJson("Desteklenmeyen komut: $cmd")
        }
    }

    private fun isLauncherPackage(pkg: String?): Boolean {
        if (pkg.isNullOrBlank()) return false
        val p = pkg.lowercase()
        return p.contains("launcher") || p.contains("miui.home") || p.contains("trebuchet") ||
            p.contains("quickstep") || p.endsWith(".home") || p.contains("poco")
    }

    private fun findAppIconOnHomeScreen(appLabel: String, rawQuery: String): Pair<Float, Float>? {
        val root = rootInActiveWindow ?: return null
        val (w, h) = getScreenSize()
        val target1 = appLabel.lowercase().trim()
        val target2 = rawQuery.lowercase().trim()
        var found: Pair<Float, Float>? = null

        fun scan(node: AccessibilityNodeInfo?) {
            if (node == null || found != null || !node.isVisibleToUser) return
            if (node.packageName?.toString() == packageName) return
            val t = node.text?.toString()?.lowercase()?.trim().orEmpty()
            val d = node.contentDescription?.toString()?.lowercase()?.trim().orEmpty()
            val matched = (t == target1 || d == target1 || t == target2 || d == target2 ||
                (target1.length >= 4 && d.startsWith(target1)))
            if (matched) {
                val rect = Rect()
                node.getBoundsInScreen(rect)
                if (rect.width() > 20 && rect.height() > 20 && rect.left >= 0 && rect.top >= 0 && rect.right <= w && rect.bottom <= h) {
                    found = ((rect.left + rect.right) / 2f) to ((rect.top + rect.bottom) / 2f)
                    return
                }
            }
            for (i in 0 until node.childCount) {
                if (found != null) break
                val child = node.getChild(i)
                scan(child)
                child?.recycle()
            }
        }

        scan(root)
        root.recycle()
        return found
    }

    private data class PermissionCheckResult(val allowed: Boolean, val reason: String = "")

    private suspend fun checkPermissionAndPrompt(
        actionType: String,
        targetX: Float,
        targetY: Float,
        activePkg: String,
        isProtected: Boolean,
        isSettings: Boolean,
        actionLabel: String
    ): PermissionCheckResult {
        val mode = config.permissionMode
        val isDangerous = config.isDangerousLabel(actionLabel)

        if (isProtected) {
            if (mode == PermissionMode.RESTRICTIVE || !config.hasTempAllow(activePkg)) {
                val decision = overlay.requestOnCursorApproval(
                    targetX = targetX,
                    targetY = targetY,
                    title = "Bankacılık / Korumalı Uygulama",
                    message = "Gemini şu işlemi yapmak istiyor: $actionLabel",
                    isBankingOrProtected = true,
                    allowTempOption = (mode != PermissionMode.RESTRICTIVE)
                )
                return when (decision) {
                    ApprovalDecision.ALLOW_ONCE -> PermissionCheckResult(true)
                    ApprovalDecision.ALLOW_5_MIN -> {
                        config.grantTempAllow(activePkg)
                        PermissionCheckResult(true)
                    }
                    ApprovalDecision.DENY -> PermissionCheckResult(false, "Kullanıcı korumalı uygulama işlemine izin vermedi.")
                }
            }
            return PermissionCheckResult(true)
        }

        if (isSettings) {
            val decision = overlay.requestOnCursorApproval(
                targetX = targetX,
                targetY = targetY,
                title = "Sistem Ayarları Onayı",
                message = "Ayarlarda şu işlem yapılacak: $actionLabel",
                isBankingOrProtected = true,
                allowTempOption = false
            )
            return if (decision == ApprovalDecision.DENY) {
                PermissionCheckResult(false, "Kullanıcı sistem ayarları işlemine izin vermedi.")
            } else {
                PermissionCheckResult(true)
            }
        }

        if (mode == PermissionMode.RESTRICTIVE) {
            val decision = overlay.requestOnCursorApproval(
                targetX = targetX,
                targetY = targetY,
                title = "Kısıtlayıcı Mod Onayı",
                message = actionLabel,
                isBankingOrProtected = false,
                allowTempOption = false
            )
            return if (decision == ApprovalDecision.DENY) {
                PermissionCheckResult(false, "Kullanıcı işlemi reddetti (Kısıtlayıcı mod).")
            } else {
                PermissionCheckResult(true)
            }
        }

        if (mode == PermissionMode.SEMI_AUTO && (actionType == "type_text" || isDangerous)) {
            val decision = overlay.requestOnCursorApproval(
                targetX = targetX,
                targetY = targetY,
                title = "Yarı Otomatik Onay",
                message = actionLabel,
                isBankingOrProtected = isDangerous,
                allowTempOption = false
            )
            return if (decision == ApprovalDecision.DENY) {
                PermissionCheckResult(false, "Kullanıcı işlemi reddetti (Yarı otomatik mod).")
            } else {
                PermissionCheckResult(true)
            }
        }

        return PermissionCheckResult(true)
    }

    private fun captureUiTree(includeNonInteractive: Boolean, activePkg: String, isProtected: Boolean): JSONObject {
        val root = rootInActiveWindow ?: return errorJson("Aktif pencere okunamadı. Erişilebilirlik servisinin açık olduğundan emin olun.")
        val (w, h) = getScreenSize()
        val elements = JSONArray()
        val shield = config.privacyShieldEnabled
        val maxNodes = 110

        fun traverse(node: AccessibilityNodeInfo?) {
            if (node == null || elements.length() >= maxNodes) return
            if (!node.isVisibleToUser) return
            if (node.packageName?.toString() == packageName) return

            val rect = Rect()
            node.getBoundsInScreen(rect)
            val validBounds = rect.width() > 4 && rect.height() > 4 && rect.right > 0 && rect.bottom > 0 && rect.left < w && rect.top < h

            val isPass = PrivacyMasker.isPasswordNode(node)
            val text = PrivacyMasker.sanitizeNodeText(node, node.text?.toString(), shield)
            val desc = PrivacyMasker.sanitizeNodeText(node, node.contentDescription?.toString(), shield)
            val interactive = node.isClickable || node.isEditable || node.isCheckable || node.isScrollable

            if (validBounds && (interactive || (includeNonInteractive && (text.isNotBlank() || desc.isNotBlank())))) {
                val item = JSONObject().apply {
                    if (text.isNotBlank()) put("text", text.take(120))
                    if (desc.isNotBlank() && desc != text) put("desc", desc.take(120))
                    if (isPass && shield) put("password", true)
                    val cls = node.className?.toString()?.substringAfterLast('.') ?: ""
                    if (cls.isNotBlank()) put("type", cls)
                    val cx = ((rect.left + rect.right) / 2).coerceIn(1, w - 1)
                    val cy = ((rect.top + rect.bottom) / 2).coerceIn(1, h - 1)
                    put("center", JSONArray().apply { put(cx); put(cy) })
                    put("bounds", JSONArray().apply { put(rect.left); put(rect.top); put(rect.right); put(rect.bottom) })
                    if (node.isClickable) put("clickable", true)
                    if (node.isEditable) put("editable", true)
                    if (node.isScrollable) put("scrollable", true)
                }
                elements.put(item)
            }

            for (i in 0 until node.childCount) {
                if (elements.length() >= maxNodes) break
                val child = node.getChild(i)
                traverse(child)
                child?.recycle()
            }
        }

        traverse(root)
        root.recycle()

        return JSONObject().apply {
            put("ok", true)
            put("package", activePkg)
            put("is_protected_app", isProtected)
            put("privacy_shield", shield)
            put("screen_width", w)
            put("screen_height", h)
            put("element_count", elements.length())
            put("elements", elements)
        }
    }

    private fun findNodeLabelAt(x: Int, y: Int): String {
        val root = rootInActiveWindow ?: return ""
        var best = ""
        var bestArea = Int.MAX_VALUE
        fun walk(node: AccessibilityNodeInfo?) {
            if (node == null || !node.isVisibleToUser) return
            if (node.packageName?.toString() == packageName) return
            val rect = Rect()
            node.getBoundsInScreen(rect)
            if (rect.contains(x, y)) {
                val area = rect.width() * rect.height()
                val label = PrivacyMasker.sanitizeNodeText(
                    node,
                    node.text?.toString()?.takeIf { it.isNotBlank() } ?: node.contentDescription?.toString(),
                    config.privacyShieldEnabled
                )
                if (label.isNotBlank() && area < bestArea) {
                    bestArea = area
                    best = label.take(40)
                }
                for (i in 0 until node.childCount) {
                    val c = node.getChild(i)
                    walk(c)
                    c?.recycle()
                }
            }
        }
        walk(root)
        root.recycle()
        return best
    }

    private suspend fun performTapGesture(x: Float, y: Float, durationMs: Long): Boolean {
        val (w, h) = getScreenSize()
        val cx = x.coerceIn(1f, (w - 1).toFloat())
        val cy = y.coerceIn(1f, (h - 1).toFloat())
        val path = Path().apply { moveTo(cx, cy) }
        val stroke = GestureDescription.StrokeDescription(path, 0L, durationMs.coerceIn(40L, 4000L))
        return dispatchGestureSuspend(GestureDescription.Builder().addStroke(stroke).build())
    }

    private suspend fun performSwipeGesture(x1: Float, y1: Float, x2: Float, y2: Float, durationMs: Long): Boolean {
        val (w, h) = getScreenSize()
        val sx = x1.coerceIn(1f, (w - 1).toFloat())
        val sy = y1.coerceIn(1f, (h - 1).toFloat())
        val ex = x2.coerceIn(1f, (w - 1).toFloat())
        val ey = y2.coerceIn(1f, (h - 1).toFloat())
        val path = Path().apply {
            moveTo(sx, sy)
            lineTo(ex, ey)
        }
        val stroke = GestureDescription.StrokeDescription(path, 0L, durationMs.coerceIn(100L, 3000L))
        return dispatchGestureSuspend(GestureDescription.Builder().addStroke(stroke).build())
    }

    private suspend fun dispatchGestureSuspend(gesture: GestureDescription): Boolean {
        val def = CompletableDeferred<Boolean>()
        val started = dispatchGesture(gesture, object : GestureResultCallback() {
            override fun onCompleted(gestureDescription: GestureDescription?) {
                if (!def.isCompleted) def.complete(true)
            }
            override fun onCancelled(gestureDescription: GestureDescription?) {
                if (!def.isCompleted) def.complete(false)
            }
        }, null)
        if (!started) return false
        return def.await()
    }

    private fun performUnicodeInput(text: String, clearFirst: Boolean, submit: Boolean): Boolean {
        val root = rootInActiveWindow ?: return false
        val focused = root.findFocus(AccessibilityNodeInfo.FOCUS_INPUT) ?: findFirstEditable(root)
        if (focused == null) {
            root.recycle()
            return false
        }
        val finalText = if (clearFirst) text else (focused.text?.toString().orEmpty() + text)
        val args = Bundle().apply {
            putCharSequence(AccessibilityNodeInfo.ACTION_ARGUMENT_SET_TEXT_CHARSEQUENCE, finalText)
        }
        var ok = focused.performAction(AccessibilityNodeInfo.ACTION_SET_TEXT, args)

        if (!ok) {
            try {
                val cm = getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
                val prevClip = cm.primaryClip
                cm.setPrimaryClip(ClipData.newPlainText("gemini_input", text))
                ok = focused.performAction(AccessibilityNodeInfo.ACTION_PASTE)
                if (prevClip != null) cm.setPrimaryClip(prevClip)
            } catch (_: Exception) {}
        }

        if (submit && Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            focused.performAction(AccessibilityNodeInfo.AccessibilityAction.ACTION_IME_ENTER.id)
        }
        focused.recycle()
        root.recycle()
        return ok
    }

    private fun findFirstEditable(node: AccessibilityNodeInfo?): AccessibilityNodeInfo? {
        if (node == null) return null
        if (node.isEditable && node.isVisibleToUser) return AccessibilityNodeInfo.obtain(node)
        for (i in 0 until node.childCount) {
            val child = node.getChild(i)
            val found = findFirstEditable(child)
            child?.recycle()
            if (found != null) return found
        }
        return null
    }

    private fun resolveAppPackage(query: String): Pair<String, String>? {
        val q = query.lowercase()
        val pm = packageManager
        val launchIntent = Intent(Intent.ACTION_MAIN).addCategory(Intent.CATEGORY_LAUNCHER)
        val apps = pm.queryIntentActivities(launchIntent, 0)
        for (ri in apps) {
            val pkg = ri.activityInfo.packageName
            if (pkg.equals(q, ignoreCase = true)) {
                return pkg to ri.loadLabel(pm).toString()
            }
        }
        var partial: Pair<String, String>? = null
        for (ri in apps) {
            val pkg = ri.activityInfo.packageName
            val label = ri.loadLabel(pm).toString()
            if (label.equals(query, ignoreCase = true)) return pkg to label
            if (partial == null && (label.lowercase().contains(q) || pkg.lowercase().contains(q))) {
                partial = pkg to label
            }
        }
        return partial
    }

    private fun getScreenSize(): Pair<Int, Int> {
        val wm = getSystemService(Context.WINDOW_SERVICE) as WindowManager
        return if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            val b = wm.currentWindowMetrics.bounds
            b.width() to b.height()
        } else {
            val dm = DisplayMetrics()
            @Suppress("DEPRECATION")
            wm.defaultDisplay.getRealMetrics(dm)
            dm.widthPixels to dm.heightPixels
        }
    }

    private fun errorJson(msg: String): JSONObject = JSONObject().apply {
        put("ok", false)
        put("error", msg)
    }
}
