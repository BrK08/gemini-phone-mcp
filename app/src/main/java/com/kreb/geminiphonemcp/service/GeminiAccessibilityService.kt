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
import android.media.AudioManager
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
import com.kreb.geminiphonemcp.security.AppLanguage
import com.kreb.geminiphonemcp.security.PermissionMode
import com.kreb.geminiphonemcp.security.PrivacyMasker
import com.kreb.geminiphonemcp.security.SecurityConfig
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import org.json.JSONArray
import org.json.JSONObject
import java.util.concurrent.atomic.AtomicLong
import kotlin.math.abs
import kotlin.math.max
import kotlin.math.roundToInt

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
    private val sessionEpoch = AtomicLong(0L)
    private var activeCommandJob: Job? = null
    private var activeAuxJob: Job? = null

    @Volatile
    private var activeReqId: String? = null
    @Volatile
    private var currentForegroundPkg: String = ""
    @Volatile
    private var lastNonGeminiPkg: String = ""
    @Volatile
    private var lastTaskSummary: String = ""

    private fun tr(trText: String, enText: String): String =
        if (config.appLanguage == AppLanguage.EN) enText else trText

    private fun ensureSessionActive(epoch: Long) {
        if (!config.remoteEnabled || sessionEpoch.get() != epoch) {
            throw CancellationException("Stopped by user")
        }
    }

    override fun onServiceConnected() {
        super.onServiceConnected()
        instance = this
        config = SecurityConfig(this)
        overlay = GeminiCursorOverlay(this) {
            abortActiveSession(
                reason = tr("Acil durdurma ile görev iptal edildi.", "Task aborted by kill switch."),
                newState = "stopped_by_killswitch"
            )
        }.apply {
            language = config.appLanguage
        }

        overlay.isMcpPrefixEnabled = { config.autoMcpTagEnabled }
        overlay.onToggleMcpPrefix = { enabled -> config.autoMcpTagEnabled = enabled }
        overlay.onLaunchNativeGeminiVoice = { launchNativeGeminiOverlay() }
        overlay.onRunQuickDemo = { runVisualDemo() }
        overlay.onSendToOfficialGemini = { prompt, prependMcp ->
            activeAuxJob?.cancel()
            activeAuxJob = scope.launch {
                overlay.allowShow()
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

    private fun abortActiveSession(reason: String, newState: String) {
        config.remoteEnabled = false
        config.clearTempAllows()
        sessionEpoch.incrementAndGet()

        activeCommandJob?.cancel()
        activeCommandJob = null
        activeAuxJob?.cancel()
        activeAuxJob = null

        val pendingReq = activeReqId
        activeReqId = null
        if (pendingReq != null) {
            try {
                socketClient?.sendResponse(
                    pendingReq,
                    JSONObject().apply {
                        put("ok", false)
                        put("aborted_by_user", true)
                        put("error", reason)
                    }
                )
            } catch (_: Exception) {}
        }

        socketClient?.stop()
        if (::overlay.isInitialized) {
            overlay.hide()
        }
        notifyState(newState)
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
            val isDenyBtn = combined.contains("izin verme") ||
                combined.contains("reddet") ||
                combined.contains("don't allow") ||
                combined.contains("deny")
            val isAllowBtn = !isDenyBtn && (
                combined.contains("izin ver") ||
                combined.contains("allow") ||
                combined.contains("her zaman") ||
                combined.contains("bir defalık") ||
                combined.contains("bir defalik")
            )
            if (isAllowBtn && config.remoteEnabled) {
                scope.launch {
                    delay(340L)
                    if (config.remoteEnabled) {
                        returnToPreviousAppIfNeeded()
                    }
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
        abortActiveSession("Service destroyed.", "disconnected")
        if (::overlay.isInitialized) {
            overlay.hideChatBubble()
        }
        scope.cancel()
        instance = null
    }

    fun applyLanguageSetting() {
        if (!::overlay.isInitialized) return
        overlay.language = config.appLanguage
        overlay.hideChatBubble()
        if (config.chatBubbleEnabled) {
            overlay.showChatBubble()
        }
        updateNotification(connectionState)
    }

    fun refreshChatBubbleState() {
        if (!::overlay.isInitialized) return
        overlay.language = config.appLanguage
        if (config.chatBubbleEnabled) {
            overlay.showChatBubble()
        } else {
            overlay.hideChatBubble()
        }
    }

    fun openQuickGeminiBar() {
        if (!::overlay.isInitialized) return
        overlay.language = config.appLanguage
        overlay.showChatBubble()
        overlay.openQuickBar()
    }

    fun startRelay() {
        activeCommandJob?.cancel()
        activeCommandJob = null
        activeReqId = null
        sessionEpoch.incrementAndGet()
        config.remoteEnabled = true
        if (::overlay.isInitialized) {
            overlay.allowShow()
        }
        if (socketClient == null) {
            socketClient = RelaySocketClient(
                config = config,
                onStateChanged = { state ->
                    notifyState(state)
                    if (state == "connected" && config.remoteEnabled) {
                        overlay.allowShow()
                        overlay.show()
                        overlay.setStatus(tr("Gemini Bağlı", "Gemini Connected"), CursorAnimMode.IDLE)
                    }
                },
                onCommand = { reqId, cmd, args ->
                    val myEpoch = sessionEpoch.get()
                    if (!config.remoteEnabled) {
                        socketClient?.sendResponse(
                            reqId,
                            JSONObject().apply {
                                put("ok", false)
                                put("aborted_by_user", true)
                                put("error", tr("Uzaktan kontrol durduruldu.", "Remote control stopped."))
                            }
                        )
                    } else {
                        activeCommandJob?.cancel()
                        activeReqId = reqId
                        activeCommandJob = scope.launch {
                            val result = try {
                                handleCommand(cmd, args, myEpoch)
                            } catch (_: CancellationException) {
                                JSONObject().apply {
                                    put("ok", false)
                                    put("aborted_by_user", true)
                                    put("error", tr("Görev kullanıcı tarafından durduruldu.", "Task stopped by user."))
                                }
                            } catch (e: Exception) {
                                errorJson(e.message ?: tr("Beklenmeyen hata.", "Unexpected error."))
                            } finally {
                                if (activeReqId == reqId) {
                                    activeReqId = null
                                }
                            }
                            if (sessionEpoch.get() == myEpoch && config.remoteEnabled) {
                                socketClient?.sendResponse(reqId, result)
                            }
                        }
                    }
                }
            )
        }
        socketClient?.start()
    }

    fun stopRelay() {
        abortActiveSession(
            reason = tr("Bağlantı kullanıcı tarafından kapatıldı.", "Disconnected by user."),
            newState = "disconnected"
        )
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
        val cleanRaw = rawPrompt.trim()
        val finalPrompt = if (prependMcp && !cleanRaw.startsWith("@Gemini Phone Mcp", ignoreCase = true)) {
            "@Gemini Phone Mcp $cleanRaw"
        } else {
            cleanRaw
        }

        try {
            val cm = getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
            cm.setPrimaryClip(ClipData.newPlainText("gemini_prompt", finalPrompt))
        } catch (_: Exception) {}

        overlay.show()
        overlay.setStatus(tr("Gemini açılıyor", "Opening Gemini"), CursorAnimMode.SCANNING)

        if (!launchOfficialGeminiApp()) {
            Toast.makeText(this, tr("Gemini uygulaması bulunamadı.", "Gemini app not found."), Toast.LENGTH_SHORT).show()
            overlay.setStatus(tr("Gemini Bağlı", "Gemini Connected"), CursorAnimMode.IDLE)
            return
        }

        var inputNode: AccessibilityNodeInfo? = null
        var tappedPromptTrigger = false

        for (attempt in 0 until 18) {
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
                        overlay.playTapAndAwaitArrival(cx, cy, tr("Giriş alanı açılıyor", "Opening input"))
                        performTapGesture(cx, cy, 65L)
                    }
                }
            }
            root.recycle()
        }

        if (inputNode == null) {
            Toast.makeText(
                this,
                tr("Komut panoya kopyalandı, Gemini'ye yapıştırabilirsin.", "Copied to clipboard, paste into Gemini."),
                Toast.LENGTH_SHORT
            ).show()
            overlay.enterThinking()
            return
        }

        val inputRect = Rect()
        inputNode.getBoundsInScreen(inputRect)
        val ix = (inputRect.left + inputRect.right) / 2f
        val iy = (inputRect.top + inputRect.bottom) / 2f
        overlay.playTyping(ix, iy, tr("Harf harf yazılıyor", "Typing characters"))

        val setOk = performHumanTyping(inputNode, finalPrompt, clearFirst = true, tx = ix, ty = iy)
        inputNode.recycle()

        if (!setOk) {
            Toast.makeText(this, tr("Komut panoya kopyalandı.", "Copied to clipboard."), Toast.LENGTH_SHORT).show()
            overlay.enterThinking()
            return
        }

        delay(480)
        var sent = false
        for (sendAttempt in 0 until 3) {
            val rootAfter = rootInActiveWindow
            val sendRect = rootAfter?.let {
                findClickableRectByKeywords(
                    it,
                    listOf("gönder", "gonder", "send", "ilet", "submit", "yanıtla", "yanitla")
                )
            }
            rootAfter?.recycle()

            if (sendRect != null) {
                val sx = (sendRect.left + sendRect.right) / 2f
                val sy = (sendRect.top + sendRect.bottom) / 2f
                overlay.playTapAndAwaitArrival(sx, sy, tr("Gönderiliyor", "Sending"))
                sent = performTapGesture(sx, sy, 70L)
                if (sent) break
            }
            delay(220)
        }

        if (!sent) {
            val rootIme = rootInActiveWindow
            val focused = rootIme?.findFocus(AccessibilityNodeInfo.FOCUS_INPUT) ?: findFirstEditable(rootIme)
            if (focused != null) {
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
                    focused.performAction(AccessibilityNodeInfo.AccessibilityAction.ACTION_IME_ENTER.id)
                }
                focused.recycle()
            }
            rootIme?.recycle()
        }

        delay(550L)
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
        val isSendLike = keywords.any { t.contains(it) || d.contains(it) }
        if (isSendLike && !d.contains("ses") && !d.contains("mikrofon") && !d.contains("voice") && !d.contains("audio")) {
            if (node.isClickable) {
                val r = Rect()
                node.getBoundsInScreen(r)
                if (r.width() > 16 && r.height() > 16) return r
            }
            var p = node.parent
            var depth = 0
            while (p != null && depth < 3) {
                if (p.isClickable) {
                    val r = Rect()
                    p.getBoundsInScreen(r)
                    if (r.width() > 16 && r.height() > 16) return r
                }
                val next = p.parent
                p.recycle()
                p = next
                depth++
            }
            p?.recycle()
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
        activeAuxJob?.cancel()
        activeAuxJob = scope.launch {
            val (w, h) = getScreenSize()
            overlay.allowShow()
            overlay.show()

            overlay.playScanning(tr("Ekran taranıyor", "Scanning screen"))
            delay(1300)

            overlay.enterThinking()
            delay(1200)

            overlay.playTapAndAwaitArrival(w * 0.30f, h * 0.36f, tr("Dokunuluyor", "Tapping"))
            delay(800)

            overlay.playSwipeAndAwaitArrival(
                w * 0.50f, h * 0.72f, w * 0.50f, h * 0.30f, 820L,
                tr("Aşağı kaydırılıyor", "Scrolling down")
            )
            delay(1000)

            overlay.playLongPressAndAwaitArrival(
                w * 0.68f, h * 0.44f, 1100L,
                tr("Basılı tutuluyor", "Long pressing")
            )
            delay(1650)

            overlay.playTyping(w * 0.46f, h * 0.58f, tr("Harf harf yazılıyor", "Typing characters"))
            delay(1100)

            overlay.showTaskSummary(
                tr(
                    "Demo tamamlandı: Tarama, dokunma, kaydırma ve basılı tutma test edildi.",
                    "Demo complete: Scan, tap, scroll, and long-press verified."
                )
            )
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
                tr("Gemini Phone MCP Bağlantısı", "Gemini Phone MCP Connection"),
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
        val modeLabel = config.permissionMode.title(config.appLanguage)
        val text = when (state) {
            "connected" -> tr("Gemini bağlı · Mod: $modeLabel", "Gemini connected · Mode: $modeLabel")
            "connecting", "reconnecting" -> tr("Relay sunucusuna bağlanılıyor...", "Connecting to relay...")
            "stopped_by_killswitch" -> tr("Acil durdurma ile bağlantı kesildi", "Stopped by kill switch")
            else -> tr("Beklemede · Bağlantı kapalı", "Standby · Disconnected")
        }
        return NotificationCompat.Builder(this, CHANNEL_ID)
            .setSmallIcon(R.drawable.ic_notif_sparkle)
            .setContentTitle("Gemini Phone MCP")
            .setContentText(text)
            .setOngoing(true)
            .setContentIntent(pi)
            .build()
    }

    private fun resolveStreamType(streamName: String?): Int = when (streamName?.lowercase()) {
        "ring", "ringer", "zil" -> AudioManager.STREAM_RING
        "notification", "bildirim" -> AudioManager.STREAM_NOTIFICATION
        "alarm" -> AudioManager.STREAM_ALARM
        "call", "arama", "voice_call" -> AudioManager.STREAM_VOICE_CALL
        else -> AudioManager.STREAM_MUSIC
    }

    private fun getVolumeSnapshot(audioManager: AudioManager): JSONObject {
        fun streamObj(streamType: Int): JSONObject {
            val cur = audioManager.getStreamVolume(streamType)
            val maxVol = audioManager.getStreamMaxVolume(streamType).coerceAtLeast(1)
            val pct = ((cur.toFloat() / maxVol.toFloat()) * 100f).roundToInt()
            return JSONObject().apply {
                put("level", cur)
                put("max", maxVol)
                put("percent", pct)
            }
        }
        return JSONObject().apply {
            put("media", streamObj(AudioManager.STREAM_MUSIC))
            put("ring", streamObj(AudioManager.STREAM_RING))
            put("notification", streamObj(AudioManager.STREAM_NOTIFICATION))
            put("alarm", streamObj(AudioManager.STREAM_ALARM))
        }
    }

    private fun adjustDeviceVolume(args: JSONObject): JSONObject {
        val am = getSystemService(Context.AUDIO_SERVICE) as AudioManager
        val streamType = resolveStreamType(args.optString("stream", "media"))
        val maxVol = am.getStreamMaxVolume(streamType).coerceAtLeast(1)
        val currentVol = am.getStreamVolume(streamType)

        val targetVol = if (args.has("volume_percent") && !args.isNull("volume_percent")) {
            val pct = args.optDouble("volume_percent", 50.0).coerceIn(0.0, 100.0)
            ((pct / 100.0) * maxVol).roundToInt().coerceIn(0, maxVol)
        } else {
            when (args.optString("direction", "").lowercase()) {
                "up", "artir", "artır" -> (currentVol + max(1, (maxVol * 0.15f).roundToInt())).coerceIn(0, maxVol)
                "down", "azalt" -> (currentVol - max(1, (maxVol * 0.15f).roundToInt())).coerceIn(0, maxVol)
                "mute", "sessiz" -> 0
                else -> currentVol
            }
        }

        am.setStreamVolume(streamType, targetVol, AudioManager.FLAG_SHOW_UI)
        val actualVol = am.getStreamVolume(streamType)
        val actualPct = ((actualVol.toFloat() / maxVol.toFloat()) * 100f).roundToInt()
        return JSONObject().apply {
            put("ok", true)
            put("action", "set_volume")
            put("stream", args.optString("stream", "media"))
            put("level", actualVol)
            put("max", maxVol)
            put("percent", actualPct)
            put("volumes", getVolumeSnapshot(am))
        }
    }

    private fun findMatchingNodeCenter(needle: String): Pair<Float, Float>? {
        val target = needle.lowercase().trim()
        if (target.isBlank()) return null
        val root = rootInActiveWindow ?: return null
        val (w, h) = getScreenSize()
        var found: Pair<Float, Float>? = null

        fun walk(node: AccessibilityNodeInfo?) {
            if (node == null || found != null || !node.isVisibleToUser) return
            if (node.packageName?.toString() == packageName) return
            val t = node.text?.toString()?.lowercase()?.trim().orEmpty()
            val d = node.contentDescription?.toString()?.lowercase()?.trim().orEmpty()
            if (t.contains(target) || d.contains(target)) {
                val rect = Rect()
                node.getBoundsInScreen(rect)
                if (rect.width() > 8 && rect.height() > 8 && rect.right > 0 && rect.bottom > 0 && rect.left < w && rect.top < h) {
                    val cx = ((rect.left + rect.right) / 2f).coerceIn(2f, (w - 2).toFloat())
                    val cy = ((rect.top + rect.bottom) / 2f).coerceIn(2f, (h - 2).toFloat())
                    found = cx to cy
                    return
                }
            }
            for (i in 0 until node.childCount) {
                if (found != null) break
                val child = node.getChild(i)
                walk(child)
                child?.recycle()
            }
        }

        walk(root)
        root.recycle()
        return found
    }

    private suspend fun handleFindAndTap(
        args: JSONObject,
        activePkg: String,
        isProtected: Boolean,
        isSettings: Boolean,
        epoch: Long
    ): JSONObject {
        ensureSessionActive(epoch)
        val targetText = args.optString("target_text", "").trim()
        if (targetText.isBlank()) return errorJson(tr("Aranacak metin boş.", "Target text is empty."))
        val maxSwipes = args.optInt("max_swipes", 6).coerceIn(0, 12)
        val scrollDir = args.optString("scroll_dir", "down").lowercase()
        val (w, h) = getScreenSize()

        overlay.playScanning(tr("Aranıyor: $targetText", "Finding: $targetText"), isProtected)
        delay(220)
        ensureSessionActive(epoch)

        var coords = findMatchingNodeCenter(targetText)
        for (attempt in 0 until maxSwipes) {
            if (coords != null) break
            ensureSessionActive(epoch)
            val (sx1, sy1, sx2, sy2, dirLabel) = when (scrollDir) {
                "up" -> listOf(w * 0.5f, h * 0.32f, w * 0.5f, h * 0.72f, tr("Yukarı kaydırılıyor", "Scrolling up"))
                "left" -> listOf(w * 0.82f, h * 0.5f, w * 0.18f, h * 0.5f, tr("Sola kaydırılıyor", "Swiping left"))
                "right" -> listOf(w * 0.18f, h * 0.5f, w * 0.82f, h * 0.5f, tr("Sağa kaydırılıyor", "Swiping right"))
                else -> listOf(w * 0.5f, h * 0.72f, w * 0.5f, h * 0.30f, tr("Aşağı kaydırılıyor", "Scrolling down"))
            }
            overlay.playSwipeAndAwaitArrival(
                sx1 as Float, sy1 as Float, sx2 as Float, sy2 as Float, 560L, dirLabel as String
            )
            ensureSessionActive(epoch)
            performSwipeGesture(sx1, sy1, sx2, sy2, 560L)
            delay(360L)
            ensureSessionActive(epoch)
            coords = findMatchingNodeCenter(targetText)
        }

        if (coords == null) {
            ensureSessionActive(epoch)
            overlay.enterThinking()
            return errorJson(tr("Bulunamadı: $targetText", "Not found: $targetText"))
        }

        val approval = checkPermissionAndPrompt(
            actionType = "tap",
            targetX = coords.first,
            targetY = coords.second,
            activePkg = activePkg,
            isProtected = isProtected,
            isSettings = isSettings,
            actionLabel = args.optString("label", "").ifBlank { tr("Tıkla: $targetText", "Tap: $targetText") }
        )
        ensureSessionActive(epoch)
        if (!approval.allowed) return errorJson(approval.reason)

        overlay.playTapAndAwaitArrival(coords.first, coords.second, targetText)
        ensureSessionActive(epoch)
        val ok = performTapGesture(coords.first, coords.second, 70L)
        delay(240L)
        ensureSessionActive(epoch)
        lastTaskSummary = targetText
        overlay.enterThinking()
        return JSONObject().apply {
            put("ok", ok)
            put("action", "find_and_tap")
            put("found_text", targetText)
            put("x", coords.first.toInt())
            put("y", coords.second.toInt())
        }
    }

    private suspend fun handleCommand(cmd: String, args: JSONObject, epoch: Long): JSONObject {
        ensureSessionActive(epoch)

        overlay.dismissSummaryAfterTap()

        val activePkg = rootInActiveWindow?.packageName?.toString() ?: currentForegroundPkg
        val isProtected = config.isProtectedApp(activePkg)
        val isSettings = config.isSystemSettingsApp(activePkg)
        val mode = config.permissionMode

        return when (cmd) {
            "find_and_tap" -> handleFindAndTap(args, activePkg, isProtected, isSettings, epoch)

            "set_volume" -> {
                val (w, h) = getScreenSize()
                val pctLabel = if (args.has("volume_percent") && !args.isNull("volume_percent")) {
                    "%${args.optDouble("volume_percent").roundToInt()}"
                } else {
                    args.optString("direction", "set")
                }
                val approval = checkPermissionAndPrompt(
                    actionType = "set_volume",
                    targetX = w * 0.90f,
                    targetY = h * 0.35f,
                    activePkg = activePkg,
                    isProtected = isProtected,
                    isSettings = isSettings,
                    actionLabel = args.optString("label", tr("Ses seviyesi: $pctLabel", "Volume: $pctLabel"))
                )
                ensureSessionActive(epoch)
                if (!approval.allowed) return errorJson(approval.reason)

                overlay.setStatus(tr("Ses: $pctLabel", "Vol: $pctLabel"), CursorAnimMode.SCANNING)
                val res = adjustDeviceVolume(args)
                delay(220)
                ensureSessionActive(epoch)
                lastTaskSummary = tr(
                    "Ses seviyesi %${res.optInt("percent")} yapıldı.",
                    "Volume set to ${res.optInt("percent")}%."
                )
                overlay.enterThinking()
                res
            }

            "show_summary" -> {
                ensureSessionActive(epoch)
                val summaryText = args.optString("text", "").ifBlank {
                    lastTaskSummary.ifBlank { tr("Görev tamamlandı.", "Task completed.") }
                }
                lastTaskSummary = summaryText
                overlay.showTaskSummary(summaryText)
                JSONObject().apply { put("ok", true); put("action", "show_summary") }
            }

            "get_device_status" -> {
                val (w, h) = getScreenSize()
                val am = getSystemService(Context.AUDIO_SERVICE) as AudioManager
                JSONObject().apply {
                    put("ok", true)
                    put("device_name", config.deviceName)
                    put("screen_width", w)
                    put("screen_height", h)
                    put("foreground_package", activePkg)
                    put("is_protected_app", isProtected)
                    put("permission_mode", mode.wireName)
                    put("privacy_shield", config.privacyShieldEnabled)
                    put("volumes", getVolumeSnapshot(am))
                }
            }

            "get_screen_elements" -> {
                returnToPreviousAppIfNeeded()
                ensureSessionActive(epoch)
                val pkgNow = rootInActiveWindow?.packageName?.toString() ?: currentForegroundPkg
                val protNow = config.isProtectedApp(pkgNow)
                overlay.show()
                overlay.playScanning(tr("Ekran taranıyor", "Scanning screen"), protNow)
                delay(280)
                ensureSessionActive(epoch)
                val includeNonInteractive = args.optBoolean("include_non_interactive", true)
                val tree = captureUiTree(includeNonInteractive, pkgNow, protNow)
                overlay.enterThinking()
                tree
            }

            "tap" -> {
                val x = args.optDouble("x", -1.0).toFloat()
                val y = args.optDouble("y", -1.0).toFloat()
                val label = args.optString("label", tr("Dokunuluyor", "Tapping"))
                if (x < 0f || y < 0f) return errorJson(tr("Geçersiz koordinat.", "Invalid coordinate."))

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
                ensureSessionActive(epoch)
                if (!approval.allowed) return errorJson(approval.reason)

                overlay.playTapAndAwaitArrival(x, y, label)
                ensureSessionActive(epoch)
                val ok = performTapGesture(x, y, 70L)
                delay(220)
                ensureSessionActive(epoch)
                lastTaskSummary = effectiveLabel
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
                val durationMs = args.optLong("duration_ms", 850L).coerceIn(450L, 3000L)
                val label = args.optString("label", tr("Basılı tutuluyor", "Long pressing"))
                if (x < 0f || y < 0f) return errorJson(tr("Geçersiz koordinat.", "Invalid coordinate."))

                val approval = checkPermissionAndPrompt(
                    actionType = "long_press",
                    targetX = x,
                    targetY = y,
                    activePkg = activePkg,
                    isProtected = isProtected,
                    isSettings = isSettings,
                    actionLabel = label
                )
                ensureSessionActive(epoch)
                if (!approval.allowed) return errorJson(approval.reason)

                overlay.playLongPressAndAwaitArrival(x, y, durationMs, label)
                ensureSessionActive(epoch)
                val ok = performTapGesture(x, y, durationMs)
                delay(260)
                ensureSessionActive(epoch)
                lastTaskSummary = label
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
                    if (dy < 0) tr("Aşağı kaydırılıyor", "Scrolling down") else tr("Yukarı kaydırılıyor", "Scrolling up")
                } else {
                    if (dx < 0) tr("Sola kaydırılıyor", "Swiping left") else tr("Sağa kaydırılıyor", "Swiping right")
                }
                val label = args.optString("label", "").ifBlank { autoDirLabel }
                if (x1 < 0f || y1 < 0f || x2 < 0f || y2 < 0f) {
                    return errorJson(tr("Geçersiz kaydırma koordinatı.", "Invalid swipe coordinate."))
                }

                val approval = checkPermissionAndPrompt(
                    actionType = "swipe",
                    targetX = x1,
                    targetY = y1,
                    activePkg = activePkg,
                    isProtected = isProtected,
                    isSettings = isSettings,
                    actionLabel = label
                )
                ensureSessionActive(epoch)
                if (!approval.allowed) return errorJson(approval.reason)

                overlay.playSwipeAndAwaitArrival(x1, y1, x2, y2, durationMs, label)
                ensureSessionActive(epoch)
                val ok = performSwipeGesture(x1, y1, x2, y2, durationMs)
                delay(240)
                ensureSessionActive(epoch)
                lastTaskSummary = label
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
                val label = args.optString("label", tr("Harf harf yazılıyor: \"$preview\"", "Typing: \"$preview\""))

                val approval = checkPermissionAndPrompt(
                    actionType = "type_text",
                    targetX = tx,
                    targetY = ty,
                    activePkg = activePkg,
                    isProtected = isProtected,
                    isSettings = isSettings,
                    actionLabel = label
                )
                ensureSessionActive(epoch)
                if (!approval.allowed) return errorJson(approval.reason)

                if (hasCoords) {
                    overlay.playTapAndAwaitArrival(tx, ty, tr("Alana odaklanılıyor", "Focusing field"))
                    ensureSessionActive(epoch)
                    performTapGesture(tx, ty, 65L)
                    delay(360)
                    ensureSessionActive(epoch)
                }
                overlay.playTyping(tx, ty, tr("Harf harf yazılıyor", "Typing characters"))
                val ok = performUnicodeInput(text, clearFirst, submit, tx, ty, epoch)
                delay(220)
                ensureSessionActive(epoch)
                lastTaskSummary = tr("\"$preview\" yazıldı.", "Typed \"$preview\".")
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
                    actionLabel = tr("Sistem tuşu: $key", "System key: $key")
                )
                ensureSessionActive(epoch)
                if (!approval.allowed) return errorJson(approval.reason)

                overlay.setStatus(tr("Tuş: $key", "Key: $key"), CursorAnimMode.SCANNING)
                val globalAction = when (key) {
                    "back" -> GLOBAL_ACTION_BACK
                    "home" -> GLOBAL_ACTION_HOME
                    "recents" -> GLOBAL_ACTION_RECENTS
                    "notifications" -> GLOBAL_ACTION_NOTIFICATIONS
                    "quick_settings" -> GLOBAL_ACTION_QUICK_SETTINGS
                    else -> return errorJson(tr("Bilinmeyen sistem tuşu: $key", "Unknown system key: $key"))
                }
                val ok = performGlobalAction(globalAction)
                delay(300)
                ensureSessionActive(epoch)
                lastTaskSummary = tr("Sistem tuşu ($key) uygulandı.", "Pressed system key ($key).")
                overlay.enterThinking()
                JSONObject().apply { put("ok", ok); put("key", key) }
            }

            "open_app" -> {
                val query = args.optString("query", "").trim()
                val visualTap = args.optBoolean("visual_tap", config.visualAppTapEnabled)
                if (query.isBlank()) return errorJson(tr("Uygulama adı veya paket adı boş.", "App name or package is empty."))
                val match = resolveAppPackage(query)
                    ?: return errorJson(tr("Uygulama bulunamadı: $query", "App not found: $query"))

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
                    actionLabel = tr("Uygulama aç: ${match.second}", "Open app: ${match.second}")
                )
                ensureSessionActive(epoch)
                if (!approval.allowed) return errorJson(approval.reason)

                overlay.show()
                var openedVisually = false
                if (visualTap) {
                    val currentPkg = rootInActiveWindow?.packageName?.toString() ?: currentForegroundPkg
                    if (!isLauncherPackage(currentPkg)) {
                        overlay.setStatus(tr("Ana ekrana dönülüyor", "Going home"), CursorAnimMode.SCANNING)
                        performGlobalAction(GLOBAL_ACTION_HOME)
                        delay(650)
                        ensureSessionActive(epoch)
                    }
                    overlay.playScanning(tr("${match.second} aranıyor", "Finding ${match.second}"))
                    val iconCenter = findAppIconOnHomeScreen(match.second, query)
                    if (iconCenter != null) {
                        overlay.playTapAndAwaitArrival(
                            iconCenter.first,
                            iconCenter.second,
                            tr("${match.second} açılıyor", "Opening ${match.second}")
                        )
                        ensureSessionActive(epoch)
                        openedVisually = performTapGesture(iconCenter.first, iconCenter.second, 70L)
                        delay(750)
                        ensureSessionActive(epoch)
                    }
                }

                if (!openedVisually) {
                    overlay.setStatus(
                        tr("Açılıyor: ${match.second}", "Opening ${match.second}"),
                        if (targetProtected) CursorAnimMode.WARNING else CursorAnimMode.SCANNING
                    )
                    val launchIntent = packageManager.getLaunchIntentForPackage(match.first)
                        ?: return errorJson(tr("Uygulama başlatılamıyor: ${match.second}", "Cannot launch: ${match.second}"))
                    launchIntent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                    startActivity(launchIntent)
                    delay(800)
                    ensureSessionActive(epoch)
                }

                lastTaskSummary = tr("${match.second} açıldı.", "Opened ${match.second}.")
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
                ensureSessionActive(epoch)
                if (returnScreen) {
                    returnToPreviousAppIfNeeded()
                    ensureSessionActive(epoch)
                    val pkg = rootInActiveWindow?.packageName?.toString() ?: currentForegroundPkg
                    overlay.playScanning(tr("Ekran taranıyor", "Scanning screen"), config.isProtectedApp(pkg))
                    delay(220)
                    ensureSessionActive(epoch)
                    val tree = captureUiTree(true, pkg, config.isProtectedApp(pkg))
                    overlay.enterThinking()
                    tree
                } else {
                    overlay.enterThinking()
                    JSONObject().apply { put("ok", true); put("waited_seconds", secs) }
                }
            }

            else -> errorJson(tr("Desteklenmeyen komut: $cmd", "Unsupported command: $cmd"))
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
                    title = tr("Bankacılık / Korumalı Uygulama", "Banking / Protected App"),
                    message = tr("Gemini şu işlemi yapmak istiyor: $actionLabel", "Gemini wants to run: $actionLabel"),
                    isBankingOrProtected = true,
                    allowTempOption = (mode != PermissionMode.RESTRICTIVE)
                )
                return when (decision) {
                    ApprovalDecision.ALLOW_ONCE -> PermissionCheckResult(true)
                    ApprovalDecision.ALLOW_5_MIN -> {
                        config.grantTempAllow(activePkg)
                        PermissionCheckResult(true)
                    }
                    ApprovalDecision.DENY -> PermissionCheckResult(
                        false,
                        tr("Kullanıcı korumalı uygulama işlemine izin vermedi.", "Denied protected app action.")
                    )
                }
            }
            return PermissionCheckResult(true)
        }

        if (isSettings) {
            val decision = overlay.requestOnCursorApproval(
                targetX = targetX,
                targetY = targetY,
                title = tr("Sistem Ayarları Onayı", "System Settings Approval"),
                message = tr("Ayarlarda şu işlem yapılacak: $actionLabel", "Will run in Settings: $actionLabel"),
                isBankingOrProtected = true,
                allowTempOption = false
            )
            return if (decision == ApprovalDecision.DENY) {
                PermissionCheckResult(false, tr("Kullanıcı sistem ayarları işlemine izin vermedi.", "Denied settings action."))
            } else {
                PermissionCheckResult(true)
            }
        }

        if (mode == PermissionMode.RESTRICTIVE) {
            val decision = overlay.requestOnCursorApproval(
                targetX = targetX,
                targetY = targetY,
                title = tr("Kısıtlayıcı Mod Onayı", "Restrictive Mode Approval"),
                message = actionLabel,
                isBankingOrProtected = false,
                allowTempOption = false
            )
            return if (decision == ApprovalDecision.DENY) {
                PermissionCheckResult(false, tr("Kullanıcı işlemi reddetti (Kısıtlayıcı mod).", "Denied in restrictive mode."))
            } else {
                PermissionCheckResult(true)
            }
        }

        if (mode == PermissionMode.SEMI_AUTO && (actionType == "type_text" || isDangerous)) {
            val decision = overlay.requestOnCursorApproval(
                targetX = targetX,
                targetY = targetY,
                title = tr("Yarı Otomatik Onay", "Semi-Auto Approval"),
                message = actionLabel,
                isBankingOrProtected = isDangerous,
                allowTempOption = false
            )
            return if (decision == ApprovalDecision.DENY) {
                PermissionCheckResult(false, tr("Kullanıcı işlemi reddetti (Yarı otomatik mod).", "Denied in semi-auto mode."))
            } else {
                PermissionCheckResult(true)
            }
        }

        return PermissionCheckResult(true)
    }

    private fun captureUiTree(includeNonInteractive: Boolean, activePkg: String, isProtected: Boolean): JSONObject {
        val root = rootInActiveWindow ?: return errorJson(
            tr("Aktif pencere okunamadı. Erişilebilirlik servisinin açık olduğundan emin olun.", "Cannot read active window.")
        )
        val (w, h) = getScreenSize()
        val elements = JSONArray()
        val shield = config.privacyShieldEnabled
        val maxNodes = 85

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
                    if (text.isNotBlank()) put("text", text.take(100))
                    if (desc.isNotBlank() && desc != text) put("desc", desc.take(100))
                    if (isPass && shield) put("password", true)
                    val cx = ((rect.left + rect.right) / 2).coerceIn(1, w - 1)
                    val cy = ((rect.top + rect.bottom) / 2).coerceIn(1, h - 1)
                    put("center", JSONArray().apply { put(cx); put(cy) })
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

    private suspend fun performHumanTyping(
        target: AccessibilityNodeInfo,
        text: String,
        clearFirst: Boolean,
        tx: Float,
        ty: Float,
        epoch: Long? = null
    ): Boolean {
        target.performAction(AccessibilityNodeInfo.ACTION_FOCUS)
        if (clearFirst) {
            val clearArgs = Bundle().apply {
                putCharSequence(AccessibilityNodeInfo.ACTION_ARGUMENT_SET_TEXT_CHARSEQUENCE, "")
            }
            target.performAction(AccessibilityNodeInfo.ACTION_SET_TEXT, clearArgs)
            delay(60L)
        }

        val prefix = if (clearFirst) "" else (target.text?.toString().orEmpty())
        val sb = StringBuilder(prefix)
        var anyCharSet = false

        for (i in 0 until text.length) {
            if (epoch != null) ensureSessionActive(epoch)
            val ch = text[i]
            if (Character.isSurrogate(ch)) {
                if (Character.isHighSurrogate(ch) && i + 1 < text.length && Character.isLowSurrogate(text[i + 1])) {
                    sb.append(ch).append(text[i + 1])
                } else {
                    continue
                }
            } else {
                sb.append(ch)
            }

            val args = Bundle().apply {
                putCharSequence(AccessibilityNodeInfo.ACTION_ARGUMENT_SET_TEXT_CHARSEQUENCE, sb.toString())
            }
            if (target.performAction(AccessibilityNodeInfo.ACTION_SET_TEXT, args)) {
                anyCharSet = true
            }
            if (i % 10 == 9) {
                val shown = sb.toString().takeLast(22)
                overlay.playTyping(tx, ty, tr("Yazılıyor: \"$shown\"", "Typing: \"$shown\""))
            }
            delay(55L)
        }

        if (anyCharSet) return true

        try {
            val cm = getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
            val prevClip = cm.primaryClip
            cm.setPrimaryClip(ClipData.newPlainText("gemini_input", text))
            val pasted = target.performAction(AccessibilityNodeInfo.ACTION_PASTE)
            if (prevClip != null) cm.setPrimaryClip(prevClip)
            if (pasted) return true
        } catch (_: Exception) {}

        return false
    }

    private suspend fun performUnicodeInput(
        text: String,
        clearFirst: Boolean,
        submit: Boolean,
        fallbackX: Float,
        fallbackY: Float,
        epoch: Long
    ): Boolean {
        val root = rootInActiveWindow ?: return false
        val focused = root.findFocus(AccessibilityNodeInfo.FOCUS_INPUT)
            ?: findFirstEditable(root)
            ?: findNodeAtPoint(root, fallbackX.toInt(), fallbackY.toInt())
        if (focused == null) {
            root.recycle()
            return false
        }
        val ok = try {
            performHumanTyping(focused, text, clearFirst, fallbackX, fallbackY, epoch)
        } finally {
            if (submit && Build.VERSION.SDK_INT >= Build.VERSION_CODES.R && sessionEpoch.get() == epoch) {
                focused.performAction(AccessibilityNodeInfo.AccessibilityAction.ACTION_IME_ENTER.id)
            }
            focused.recycle()
            root.recycle()
        }
        return ok
    }

    private fun findNodeAtPoint(root: AccessibilityNodeInfo, x: Int, y: Int): AccessibilityNodeInfo? {
        var best: AccessibilityNodeInfo? = null
        var bestArea = Int.MAX_VALUE
        fun walk(node: AccessibilityNodeInfo?) {
            if (node == null || !node.isVisibleToUser) return
            val rect = Rect()
            node.getBoundsInScreen(rect)
            if (rect.contains(x, y)) {
                val area = rect.width() * rect.height()
                if ((node.isEditable || node.isFocusable || node.isClickable) && area < bestArea) {
                    bestArea = area
                    best?.recycle()
                    best = AccessibilityNodeInfo.obtain(node)
                }
                for (i in 0 until node.childCount) {
                    val c = node.getChild(i)
                    walk(c)
                    c?.recycle()
                }
            }
        }
        walk(root)
        return best
    }

    private fun findFirstEditable(node: AccessibilityNodeInfo?): AccessibilityNodeInfo? {
        if (node == null || !node.isVisibleToUser) return null
        if (node.isEditable) return AccessibilityNodeInfo.obtain(node)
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
