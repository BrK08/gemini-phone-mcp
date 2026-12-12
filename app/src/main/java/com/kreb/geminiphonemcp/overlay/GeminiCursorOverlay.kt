package com.kreb.geminiphonemcp.overlay

import android.animation.ValueAnimator
import android.content.Context
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.LinearGradient
import android.graphics.Matrix
import android.graphics.Paint
import android.graphics.Path
import android.graphics.PixelFormat
import android.graphics.RadialGradient
import android.graphics.RectF
import android.graphics.Shader
import android.graphics.SweepGradient
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.provider.Settings
import android.text.Editable
import android.text.TextWatcher
import android.util.DisplayMetrics
import android.view.Gravity
import android.view.MotionEvent
import android.view.View
import android.view.WindowManager
import android.view.animation.DecelerateInterpolator
import android.view.animation.LinearInterpolator
import android.view.inputmethod.EditorInfo
import android.widget.EditText
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.ProgressBar
import android.widget.TextView
import androidx.core.content.ContextCompat
import com.kreb.geminiphonemcp.R
import kotlinx.coroutines.CompletableDeferred
import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.atan2
import kotlin.math.cos
import kotlin.math.hypot
import kotlin.math.max
import kotlin.math.min
import kotlin.math.sin

enum class ApprovalDecision {
    ALLOW_ONCE,
    ALLOW_5_MIN,
    DENY
}

enum class CursorAnimMode {
    IDLE,
    THINKING,
    PREPARING,
    SCANNING,
    TAP,
    LONG_PRESS,
    SWIPE_SCROLL,
    TYPING,
    WARNING
}

class GeminiCursorOverlay(
    private val context: Context,
    private val onKillSwitch: () -> Unit
) {
    private val wm = context.getSystemService(Context.WINDOW_SERVICE) as WindowManager
    private val mainHandler = Handler(Looper.getMainLooper())
    private val density = context.resources.displayMetrics.density

    private var cursorView: SparkleCursorView? = null
    private var killSwitchView: View? = null
    private var approvalView: View? = null
    private var approvalTimerAnimator: ValueAnimator? = null
    private var currentDeferred: CompletableDeferred<ApprovalDecision>? = null

    private var quickOrbView: View? = null
    private var quickBarView: View? = null
    private var quickChipsVisible = true

    private val pendingPhaseRunnables = mutableListOf<Runnable>()

    var onSendToOfficialGemini: ((prompt: String, prependMcp: Boolean) -> Unit)? = null
    var onLaunchNativeGeminiVoice: (() -> Unit)? = null
    var onRunQuickDemo: (() -> Unit)? = null
    var onToggleMcpPrefix: ((Boolean) -> Unit)? = null
    var isMcpPrefixEnabled: (() -> Boolean)? = null

    private var screenWidth = 1080
    private var screenHeight = 2400

    init {
        refreshScreenMetrics()
    }

    fun canDrawOverlays(): Boolean = Settings.canDrawOverlays(context)

    fun refreshScreenMetrics() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            val bounds = wm.currentWindowMetrics.bounds
            screenWidth = bounds.width()
            screenHeight = bounds.height()
        } else {
            val dm = DisplayMetrics()
            @Suppress("DEPRECATION")
            wm.defaultDisplay.getRealMetrics(dm)
            screenWidth = dm.widthPixels
            screenHeight = dm.heightPixels
        }
    }

    private fun overlayWindowType(): Int =
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY
        } else {
            @Suppress("DEPRECATION")
            WindowManager.LayoutParams.TYPE_PHONE
        }

    private fun cancelScheduledPhases() {
        for (r in pendingPhaseRunnables) {
            mainHandler.removeCallbacks(r)
        }
        pendingPhaseRunnables.clear()
    }

    private fun schedulePhase(delayMs: Long, action: () -> Unit) {
        val r = Runnable { action() }
        pendingPhaseRunnables.add(r)
        mainHandler.postDelayed(r, delayMs)
    }

    fun show() {
        mainHandler.post {
            if (!canDrawOverlays()) return@post
            refreshScreenMetrics()
            if (cursorView == null) {
                val view = SparkleCursorView(context)
                val params = WindowManager.LayoutParams(
                    WindowManager.LayoutParams.MATCH_PARENT,
                    WindowManager.LayoutParams.MATCH_PARENT,
                    overlayWindowType(),
                    WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or
                        WindowManager.LayoutParams.FLAG_NOT_TOUCHABLE or
                        WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN or
                        WindowManager.LayoutParams.FLAG_LAYOUT_NO_LIMITS,
                    PixelFormat.TRANSLUCENT
                ).apply {
                    gravity = Gravity.TOP or Gravity.START
                    if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
                        layoutInDisplayCutoutMode =
                            WindowManager.LayoutParams.LAYOUT_IN_DISPLAY_CUTOUT_MODE_SHORT_EDGES
                    }
                }
                try {
                    wm.addView(view, params)
                    cursorView = view
                } catch (_: Exception) {}
            }
            showKillSwitch()
        }
    }

    fun hide() {
        mainHandler.post {
            cancelScheduledPhases()
            dismissApproval(ApprovalDecision.DENY)
            cursorView?.let {
                try { wm.removeView(it) } catch (_: Exception) {}
            }
            cursorView = null
            killSwitchView?.let {
                try { wm.removeView(it) } catch (_: Exception) {}
            }
            killSwitchView = null
        }
    }

    fun setStatus(label: String, mode: CursorAnimMode = CursorAnimMode.IDLE) {
        mainHandler.post {
            cancelScheduledPhases()
            if (cursorView == null) show()
            cursorView?.setStatusAndMode(label, mode)
        }
    }

    fun enterConnectedIdleCycle() {
        mainHandler.post {
            cancelScheduledPhases()
            if (cursorView == null) show()
            cursorView?.setStatusAndMode("Gemini Bağlı", CursorAnimMode.IDLE)
            schedulePhase(3800L) {
                cursorView?.setStatusAndMode("Komut bekleniyor", CursorAnimMode.IDLE)
            }
        }
    }

    fun enterPostActionThinking() {
        mainHandler.post {
            cancelScheduledPhases()
            if (cursorView == null) show()
            cursorView?.setStatusAndMode("Gemini düşünüyor", CursorAnimMode.THINKING)
            schedulePhase(4200L) {
                cursorView?.setStatusAndMode("Sonraki adım planlanıyor", CursorAnimMode.THINKING)
            }
            schedulePhase(9600L) {
                cursorView?.setStatusAndMode("İşleme geçilecek", CursorAnimMode.PREPARING)
            }
            schedulePhase(16500L) {
                cursorView?.setStatusAndMode("Hazır · Dinlemede", CursorAnimMode.IDLE)
            }
        }
    }

    fun playScanning(label: String = "Ekran taranıyor", warning: Boolean = false) {
        mainHandler.post {
            cancelScheduledPhases()
            if (cursorView == null) show()
            cursorView?.playScan(label, warning)
        }
    }

    fun playTapPulse(x: Float, y: Float, label: String = "") {
        mainHandler.post {
            cancelScheduledPhases()
            if (cursorView == null) show()
            cursorView?.playTap(x, y, label)
        }
    }

    fun playLongPress(x: Float, y: Float, durationMs: Long, label: String = "") {
        mainHandler.post {
            cancelScheduledPhases()
            if (cursorView == null) show()
            cursorView?.playLongPress(x, y, durationMs, label)
        }
    }

    fun playSwipe(x1: Float, y1: Float, x2: Float, y2: Float, durationMs: Long, label: String = "") {
        mainHandler.post {
            cancelScheduledPhases()
            if (cursorView == null) show()
            cursorView?.playSwipe(x1, y1, x2, y2, durationMs, label)
        }
    }

    fun playTyping(x: Float, y: Float, label: String = "Metin yazılıyor") {
        mainHandler.post {
            cancelScheduledPhases()
            if (cursorView == null) show()
            cursorView?.playTyping(x, y, label)
        }
    }

    fun showChatBubble() {
        mainHandler.post {
            if (!canDrawOverlays() || quickOrbView != null) return@post
            refreshScreenMetrics()

            val orb = GeminiOrbView(context)
            val size = dp(48)
            val params = WindowManager.LayoutParams(
                size,
                size,
                overlayWindowType(),
                WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or
                    WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN,
                PixelFormat.TRANSLUCENT
            ).apply {
                gravity = Gravity.TOP or Gravity.START
                x = max(dp(8), screenWidth - size - dp(12))
                y = (screenHeight * 0.44f).toInt()
            }

            var startX = 0
            var startY = 0
            var touchX = 0f
            var touchY = 0f
            var moved = false

            orb.setOnTouchListener { _, event ->
                when (event.action) {
                    MotionEvent.ACTION_DOWN -> {
                        startX = params.x
                        startY = params.y
                        touchX = event.rawX
                        touchY = event.rawY
                        moved = false
                        true
                    }
                    MotionEvent.ACTION_MOVE -> {
                        val dx = (event.rawX - touchX).toInt()
                        val dy = (event.rawY - touchY).toInt()
                        if (abs(dx) > dp(6) || abs(dy) > dp(6)) moved = true
                        params.x = (startX + dx).coerceIn(dp(6), max(dp(6), screenWidth - size - dp(6)))
                        params.y = (startY + dy).coerceIn(dp(44), max(dp(44), screenHeight - size - dp(64)))
                        try { wm.updateViewLayout(orb, params) } catch (_: Exception) {}
                        true
                    }
                    MotionEvent.ACTION_UP -> {
                        if (!moved) {
                            if (quickBarView == null) openQuickBar() else closeQuickBar()
                        } else {
                            val snapRight = params.x + size / 2 > screenWidth / 2
                            val targetX = if (snapRight) max(dp(8), screenWidth - size - dp(10)) else dp(10)
                            val fromX = params.x
                            ValueAnimator.ofInt(fromX, targetX).apply {
                                duration = 220L
                                interpolator = DecelerateInterpolator()
                                addUpdateListener { anim ->
                                    params.x = anim.animatedValue as Int
                                    try { wm.updateViewLayout(orb, params) } catch (_: Exception) {}
                                }
                                start()
                            }
                        }
                        true
                    }
                    else -> false
                }
            }

            try {
                wm.addView(orb, params)
                quickOrbView = orb
            } catch (_: Exception) {}
        }
    }

    fun hideChatBubble() {
        mainHandler.post {
            closeQuickBar()
            quickOrbView?.let {
                try { wm.removeView(it) } catch (_: Exception) {}
            }
            quickOrbView = null
        }
    }

    fun openQuickBar() {
        mainHandler.post {
            if (!canDrawOverlays()) return@post
            refreshScreenMetrics()
            if (quickBarView != null) return@post

            val outer = LinearLayout(context).apply {
                orientation = LinearLayout.VERTICAL
                setPadding(dp(10), 0, dp(10), dp(10))
            }

            val chipsRow = LinearLayout(context).apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = Gravity.START or Gravity.CENTER_VERTICAL
                visibility = if (quickChipsVisible) View.VISIBLE else View.GONE
                layoutParams = LinearLayout.LayoutParams(
                    LinearLayout.LayoutParams.MATCH_PARENT,
                    LinearLayout.LayoutParams.WRAP_CONTENT
                ).apply { bottomMargin = dp(8) }
            }

            fun makeQuickChip(label: String, highlighted: Boolean = false, onClick: () -> Unit): TextView {
                val bg = GradientDrawable().apply {
                    shape = GradientDrawable.RECTANGLE
                    cornerRadius = dp(999).toFloat()
                    setColor(if (highlighted) Color.parseColor("#E61D2F4A") else Color.parseColor("#EB16161B"))
                    setStroke(dp(1), if (highlighted) Color.parseColor("#60A5FA") else Color.parseColor("#2F2F38"))
                }
                return TextView(context).apply {
                    text = label
                    setTextColor(if (highlighted) Color.parseColor("#BFDBFE") else Color.parseColor("#E4E4E7"))
                    textSize = 12f
                    typeface = Typeface.create("sans-serif-medium", Typeface.NORMAL)
                    background = bg
                    setPadding(dp(12), dp(7), dp(12), dp(7))
                    layoutParams = LinearLayout.LayoutParams(
                        LinearLayout.LayoutParams.WRAP_CONTENT,
                        LinearLayout.LayoutParams.WRAP_CONTENT
                    ).apply { marginEnd = dp(7) }
                    setOnClickListener { onClick() }
                }
            }

            chipsRow.addView(makeQuickChip("Ekranı incele") {
                val mcp = isMcpPrefixEnabled?.invoke() ?: false
                closeQuickBar()
                onSendToOfficialGemini?.invoke("Şu anki ekranımı oku ve ne gördüğünü özetle.", mcp)
            })

            chipsRow.addView(makeQuickChip("Spotify'ı aç") {
                val mcp = isMcpPrefixEnabled?.invoke() ?: false
                closeQuickBar()
                onSendToOfficialGemini?.invoke("Spotify'ı aç ve beğenilen şarkılarımdan ilk 10 tanesini söyle.", mcp)
            })

            var mcpOn = isMcpPrefixEnabled?.invoke() ?: false
            lateinit var mcpChip: TextView
            mcpChip = makeQuickChip(if (mcpOn) "@MCP Açık" else "@MCP", mcpOn) {
                mcpOn = !mcpOn
                onToggleMcpPrefix?.invoke(mcpOn)
                mcpChip.text = if (mcpOn) "@MCP Açık" else "@MCP"
                mcpChip.setTextColor(if (mcpOn) Color.parseColor("#BFDBFE") else Color.parseColor("#A1A1AA"))
                mcpChip.background = GradientDrawable().apply {
                    shape = GradientDrawable.RECTANGLE
                    cornerRadius = dp(999).toFloat()
                    setColor(if (mcpOn) Color.parseColor("#E61D2F4A") else Color.parseColor("#EB16161B"))
                    setStroke(dp(1), if (mcpOn) Color.parseColor("#60A5FA") else Color.parseColor("#2F2F38"))
                }
            }
            chipsRow.addView(mcpChip)
            outer.addView(chipsRow)

            val handleRow = LinearLayout(context).apply {
                gravity = Gravity.CENTER
                layoutParams = LinearLayout.LayoutParams(
                    LinearLayout.LayoutParams.MATCH_PARENT,
                    LinearLayout.LayoutParams.WRAP_CONTENT
                ).apply { bottomMargin = dp(4) }
                addView(TextView(context).apply {
                    text = "⌄"
                    setTextColor(Color.parseColor("#A1A1AA"))
                    textSize = 16f
                    setPadding(dp(20), dp(0), dp(20), dp(2))
                    setOnClickListener { closeQuickBar() }
                })
            }
            outer.addView(handleRow)

            val dock = GeminiLuminousDock(context).apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = Gravity.CENTER_VERTICAL
                setPadding(dp(14), dp(10), dp(10), dp(10))
                elevation = dp(16).toFloat()
            }

            val plusBtn = LinearLayout(context).apply {
                gravity = Gravity.CENTER
                layoutParams = LinearLayout.LayoutParams(dp(38), dp(38)).apply { marginEnd = dp(6) }
                addView(ImageView(context).apply {
                    setImageResource(R.drawable.ic_plus)
                    setColorFilter(Color.parseColor("#E4E4E7"))
                    layoutParams = LinearLayout.LayoutParams(dp(22), dp(22))
                })
                setOnClickListener {
                    quickChipsVisible = !quickChipsVisible
                    chipsRow.visibility = if (quickChipsVisible) View.VISIBLE else View.GONE
                }
            }
            dock.addView(plusBtn)

            val input = EditText(context).apply {
                hint = "Gemini'a sorun"
                setHintTextColor(Color.parseColor("#9CA3AF"))
                setTextColor(Color.parseColor("#F4F4F5"))
                textSize = 15.5f
                background = null
                maxLines = 3
                setPadding(dp(4), dp(6), dp(8), dp(6))
                imeOptions = EditorInfo.IME_ACTION_SEND
                layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f)
            }
            dock.addView(input)

            val micBtn = LinearLayout(context).apply {
                gravity = Gravity.CENTER
                background = ContextCompat.getDrawable(context, R.drawable.bg_gemini_mic_circle)
                layoutParams = LinearLayout.LayoutParams(dp(40), dp(40)).apply { marginEnd = dp(8) }
                addView(ImageView(context).apply {
                    setImageResource(R.drawable.ic_mic)
                    setColorFilter(Color.parseColor("#BFDBFE"))
                    layoutParams = LinearLayout.LayoutParams(dp(19), dp(19))
                })
                setOnClickListener {
                    closeQuickBar()
                    onLaunchNativeGeminiVoice?.invoke()
                }
            }
            dock.addView(micBtn)

            val actionIcon = ImageView(context).apply {
                setImageResource(R.drawable.ic_waveform)
                setColorFilter(Color.parseColor("#E4E4E7"))
                layoutParams = LinearLayout.LayoutParams(dp(20), dp(20))
            }
            val rightBtn = LinearLayout(context).apply {
                gravity = Gravity.CENTER
                layoutParams = LinearLayout.LayoutParams(dp(40), dp(40))
                addView(actionIcon)
            }

            fun updateRightButton(hasText: Boolean) {
                if (hasText) {
                    rightBtn.background = GradientDrawable().apply {
                        shape = GradientDrawable.OVAL
                        setColor(Color.parseColor("#F4F4F5"))
                    }
                    actionIcon.setImageResource(R.drawable.ic_send)
                    actionIcon.setColorFilter(Color.parseColor("#09090B"))
                } else {
                    rightBtn.background = null
                    actionIcon.setImageResource(R.drawable.ic_waveform)
                    actionIcon.setColorFilter(Color.parseColor("#E4E4E7"))
                }
            }

            fun submitPrompt() {
                val prompt = input.text?.toString()?.trim().orEmpty()
                if (prompt.isBlank()) {
                    closeQuickBar()
                    onLaunchNativeGeminiVoice?.invoke()
                    return
                }
                val mcp = isMcpPrefixEnabled?.invoke() ?: false
                closeQuickBar()
                onSendToOfficialGemini?.invoke(prompt, mcp)
            }

            input.addTextChangedListener(object : TextWatcher {
                override fun beforeTextChanged(s: CharSequence?, start: Int, count: Int, after: Int) {}
                override fun onTextChanged(s: CharSequence?, start: Int, before: Int, count: Int) {
                    updateRightButton(!s.isNullOrBlank())
                }
                override fun afterTextChanged(s: Editable?) {}
            })

            input.setOnEditorActionListener { _, actionId, _ ->
                if (actionId == EditorInfo.IME_ACTION_SEND) {
                    submitPrompt()
                    true
                } else false
            }

            rightBtn.setOnClickListener { submitPrompt() }
            dock.addView(rightBtn)
            outer.addView(dock)

            val params = WindowManager.LayoutParams(
                WindowManager.LayoutParams.MATCH_PARENT,
                WindowManager.LayoutParams.WRAP_CONTENT,
                overlayWindowType(),
                WindowManager.LayoutParams.FLAG_NOT_TOUCH_MODAL or
                    WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN,
                PixelFormat.TRANSLUCENT
            ).apply {
                gravity = Gravity.BOTTOM or Gravity.CENTER_HORIZONTAL
                softInputMode = WindowManager.LayoutParams.SOFT_INPUT_ADJUST_RESIZE
            }

            try {
                wm.addView(outer, params)
                quickBarView = outer
            } catch (_: Exception) {}
        }
    }

    fun closeQuickBar() {
        mainHandler.post {
            quickBarView?.let {
                try { wm.removeView(it) } catch (_: Exception) {}
            }
            quickBarView = null
        }
    }

    suspend fun requestOnCursorApproval(
        targetX: Float,
        targetY: Float,
        title: String,
        message: String,
        isBankingOrProtected: Boolean,
        allowTempOption: Boolean,
        timeoutMs: Long = 25000L
    ): ApprovalDecision {
        val deferred = CompletableDeferred<ApprovalDecision>()
        mainHandler.post {
            cancelScheduledPhases()
            if (!canDrawOverlays()) {
                deferred.complete(ApprovalDecision.DENY)
                return@post
            }
            refreshScreenMetrics()
            if (cursorView == null) show()
            cursorView?.animateMoveTo(targetX, targetY, "Onay bekleniyor", CursorAnimMode.WARNING, null)
            dismissApproval(ApprovalDecision.DENY)
            currentDeferred = deferred

            val cardWidth = min((screenWidth * 0.86f).toInt(), dp(312))
            val container = LinearLayout(context).apply {
                orientation = LinearLayout.VERTICAL
                background = ContextCompat.getDrawable(
                    context,
                    if (isBankingOrProtected) R.drawable.bg_approval_card_warn else R.drawable.bg_approval_card
                )
                setPadding(dp(15), dp(13), dp(15), dp(13))
                elevation = dp(12).toFloat()
            }

            val header = LinearLayout(context).apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = Gravity.CENTER_VERTICAL
            }
            val iconView = ImageView(context).apply {
                setImageResource(if (isBankingOrProtected) R.drawable.ic_warning else R.drawable.ic_shield_lock)
                if (!isBankingOrProtected) {
                    setColorFilter(Color.parseColor("#E4E4E7"))
                }
                layoutParams = LinearLayout.LayoutParams(dp(19), dp(19)).apply {
                    marginEnd = dp(8)
                }
            }
            val titleView = TextView(context).apply {
                text = title
                setTextColor(if (isBankingOrProtected) Color.parseColor("#FCD34D") else Color.parseColor("#F4F4F5"))
                textSize = 13.5f
                setTypeface(Typeface.DEFAULT_BOLD)
            }
            header.addView(iconView)
            header.addView(titleView)
            container.addView(header)

            val msgView = TextView(context).apply {
                text = message
                setTextColor(Color.parseColor("#A1A1AA"))
                textSize = 12.5f
                setPadding(0, dp(6), 0, dp(9))
            }
            container.addView(msgView)

            val progressBar = ProgressBar(context, null, android.R.attr.progressBarStyleHorizontal).apply {
                max = 1000
                progress = 1000
                layoutParams = LinearLayout.LayoutParams(
                    LinearLayout.LayoutParams.MATCH_PARENT,
                    dp(3)
                ).apply { bottomMargin = dp(10) }
                progressDrawable?.setTint(
                    if (isBankingOrProtected) Color.parseColor("#F59E0B") else Color.parseColor("#8AB4F8")
                )
            }
            container.addView(progressBar)

            val btnRow = LinearLayout(context).apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = Gravity.CENTER_VERTICAL
            }

            fun makeActionButton(
                label: String,
                iconRes: Int,
                bgRes: Int,
                decision: ApprovalDecision
            ): LinearLayout {
                return LinearLayout(context).apply {
                    orientation = LinearLayout.HORIZONTAL
                    gravity = Gravity.CENTER
                    background = ContextCompat.getDrawable(context, bgRes)
                    setPadding(dp(8), dp(8), dp(8), dp(8))
                    layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f).apply {
                        marginEnd = dp(6)
                    }
                    val iv = ImageView(context).apply {
                        setImageResource(iconRes)
                        layoutParams = LinearLayout.LayoutParams(dp(15), dp(15)).apply { marginEnd = dp(4) }
                    }
                    val tv = TextView(context).apply {
                        text = label
                        setTextColor(Color.WHITE)
                        textSize = 12f
                        setTypeface(Typeface.DEFAULT_BOLD)
                        maxLines = 1
                    }
                    addView(iv)
                    addView(tv)
                    setOnClickListener { dismissApproval(decision) }
                }
            }

            btnRow.addView(makeActionButton("İzin Ver", R.drawable.ic_check, R.drawable.bg_btn_allow, ApprovalDecision.ALLOW_ONCE))
            if (allowTempOption) {
                btnRow.addView(makeActionButton("5 dk", R.drawable.ic_clock, R.drawable.bg_btn_temp, ApprovalDecision.ALLOW_5_MIN))
            }
            val denyBtn = makeActionButton("Reddet", R.drawable.ic_close, R.drawable.bg_btn_deny, ApprovalDecision.DENY)
            (denyBtn.layoutParams as LinearLayout.LayoutParams).marginEnd = 0
            btnRow.addView(denyBtn)
            container.addView(btnRow)

            val estimatedHeight = dp(152)
            val posX = (targetX.toInt() - cardWidth / 2).coerceIn(dp(12), max(dp(12), screenWidth - cardWidth - dp(12)))
            val posY = if (targetY.toInt() - estimatedHeight - dp(34) > dp(44)) {
                targetY.toInt() - estimatedHeight - dp(34)
            } else {
                min(max(dp(44), screenHeight - estimatedHeight - dp(40)), targetY.toInt() + dp(42))
            }.coerceAtLeast(dp(40))

            val params = WindowManager.LayoutParams(
                cardWidth,
                WindowManager.LayoutParams.WRAP_CONTENT,
                overlayWindowType(),
                WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or
                    WindowManager.LayoutParams.FLAG_NOT_TOUCH_MODAL or
                    WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN,
                PixelFormat.TRANSLUCENT
            ).apply {
                gravity = Gravity.TOP or Gravity.START
                x = posX
                y = posY
            }

            try {
                wm.addView(container, params)
                approvalView = container
            } catch (_: Exception) {
                deferred.complete(ApprovalDecision.DENY)
                return@post
            }

            approvalTimerAnimator = ValueAnimator.ofInt(1000, 0).apply {
                duration = timeoutMs
                interpolator = LinearInterpolator()
                addUpdateListener { anim ->
                    progressBar.progress = anim.animatedValue as Int
                }
                addListener(object : android.animation.AnimatorListenerAdapter() {
                    override fun onAnimationEnd(animation: android.animation.Animator) {
                        if (currentDeferred === deferred) {
                            dismissApproval(ApprovalDecision.DENY)
                        }
                    }
                })
                start()
            }
        }
        return deferred.await()
    }

    private fun dismissApproval(decision: ApprovalDecision) {
        approvalTimerAnimator?.cancel()
        approvalTimerAnimator = null
        approvalView?.let {
            try { wm.removeView(it) } catch (_: Exception) {}
        }
        approvalView = null
        val def = currentDeferred
        currentDeferred = null
        if (def != null && !def.isCompleted) {
            def.complete(decision)
        }
        cursorView?.setStatusAndMode("İşleme geçiliyor", CursorAnimMode.PREPARING)
    }

    private fun showKillSwitch() {
        if (killSwitchView != null || !canDrawOverlays()) return
        val pill = LinearLayout(context).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            background = ContextCompat.getDrawable(context, R.drawable.bg_kill_pill)
            setPadding(dp(10), dp(7), dp(12), dp(7))
            elevation = dp(8).toFloat()
        }
        val stopIcon = ImageView(context).apply {
            setImageResource(R.drawable.ic_stop)
            layoutParams = LinearLayout.LayoutParams(dp(13), dp(13)).apply { marginEnd = dp(6) }
        }
        val label = TextView(context).apply {
            text = "Durdur"
            setTextColor(Color.parseColor("#FCA5A5"))
            textSize = 11.5f
            setTypeface(Typeface.DEFAULT_BOLD)
        }
        pill.addView(stopIcon)
        pill.addView(label)

        val params = WindowManager.LayoutParams(
            WindowManager.LayoutParams.WRAP_CONTENT,
            WindowManager.LayoutParams.WRAP_CONTENT,
            overlayWindowType(),
            WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or
                WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN,
            PixelFormat.TRANSLUCENT
        ).apply {
            gravity = Gravity.TOP or Gravity.END
            x = dp(10)
            y = (screenHeight * 0.24f).toInt()
        }

        var initialY = 0
        var initialTouchY = 0f
        var moved = false
        pill.setOnTouchListener { _, event ->
            when (event.action) {
                MotionEvent.ACTION_DOWN -> {
                    initialY = params.y
                    initialTouchY = event.rawY
                    moved = false
                    true
                }
                MotionEvent.ACTION_MOVE -> {
                    val dy = (event.rawY - initialTouchY).toInt()
                    if (abs(dy) > dp(6)) moved = true
                    params.y = (initialY + dy).coerceIn(dp(48), max(dp(48), screenHeight - dp(120)))
                    try { wm.updateViewLayout(pill, params) } catch (_: Exception) {}
                    true
                }
                MotionEvent.ACTION_UP -> {
                    if (!moved) onKillSwitch()
                    true
                }
                else -> false
            }
        }

        try {
            wm.addView(pill, params)
            killSwitchView = pill
        } catch (_: Exception) {}
    }

    private fun dp(value: Int): Int = (value * density).toInt()

    private inner class GeminiOrbView(context: Context) : View(context) {
        private val bgPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = Color.parseColor("#F0131317")
            style = Paint.Style.FILL
        }
        private val rimPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            style = Paint.Style.STROKE
            strokeWidth = 1.5f * density
        }
        private val starPaint = Paint(Paint.ANTI_ALIAS_FLAG)
        private val starPath = Path()

        override fun onDraw(canvas: Canvas) {
            super.onDraw(canvas)
            val cx = width / 2f
            val cy = height / 2f
            val rad = min(cx, cy) - 2f * density
            canvas.drawCircle(cx, cy, rad, bgPaint)

            rimPaint.shader = LinearGradient(
                cx - rad, cy - rad, cx + rad, cy + rad,
                intArrayOf(
                    Color.parseColor("#8AB4F8"),
                    Color.parseColor("#38BDF8"),
                    Color.parseColor("#2E2E38")
                ),
                floatArrayOf(0f, 0.35f, 1f),
                Shader.TileMode.CLAMP
            )
            canvas.drawCircle(cx, cy, rad, rimPaint)

            val r = rad * 0.56f
            val inner = r * 0.27f
            starPath.reset()
            starPath.moveTo(cx, cy - r)
            starPath.quadTo(cx + inner * 0.55f, cy - inner * 0.55f, cx + r, cy)
            starPath.quadTo(cx + inner * 0.55f, cy + inner * 0.55f, cx, cy + r)
            starPath.quadTo(cx - inner * 0.55f, cy + inner * 0.55f, cx - r, cy)
            starPath.quadTo(cx - inner * 0.55f, cy - inner * 0.55f, cx, cy - r)
            starPath.close()

            starPaint.shader = LinearGradient(
                cx - r, cy - r, cx + r, cy + r,
                intArrayOf(
                    Color.parseColor("#60A5FA"),
                    Color.parseColor("#A855F7"),
                    Color.parseColor("#38BDF8")
                ),
                floatArrayOf(0f, 0.52f, 1f),
                Shader.TileMode.CLAMP
            )
            canvas.drawPath(starPath, starPaint)
        }
    }

    private inner class GeminiLuminousDock(context: Context) : LinearLayout(context) {
        private val fillPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = Color.parseColor("#F5141418")
            style = Paint.Style.FILL
        }
        private val strokePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            style = Paint.Style.STROKE
            strokeWidth = 1.4f * density
        }
        private val topGlowPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            style = Paint.Style.STROKE
            strokeWidth = 3.2f * density
        }
        private val rect = RectF()

        init {
            setWillNotDraw(false)
        }

        override fun onDraw(canvas: Canvas) {
            val radius = 28f * density
            val pad = 1.5f * density
            rect.set(pad, pad, width - pad, height - pad)
            canvas.drawRoundRect(rect, radius, radius, fillPaint)

            topGlowPaint.shader = LinearGradient(
                0f, 0f, width.toFloat(), 0f,
                intArrayOf(
                    Color.argb(30, 96, 165, 250),
                    Color.argb(110, 96, 165, 250),
                    Color.argb(120, 168, 85, 247),
                    Color.argb(95, 56, 189, 248),
                    Color.argb(30, 56, 189, 248)
                ),
                floatArrayOf(0f, 0.22f, 0.52f, 0.78f, 1f),
                Shader.TileMode.CLAMP
            )
            canvas.drawLine(radius, pad + 0.5f * density, width - radius, pad + 0.5f * density, topGlowPaint)

            strokePaint.shader = LinearGradient(
                0f, 0f, 0f, height.toFloat(),
                intArrayOf(
                    Color.parseColor("#667C9EFF"),
                    Color.parseColor("#2A2A34")
                ),
                null,
                Shader.TileMode.CLAMP
            )
            canvas.drawRoundRect(rect, radius, radius, strokePaint)
            super.onDraw(canvas)
        }
    }

    private inner class SparkleCursorView(context: Context) : View(context) {
        private var curX = screenWidth * 0.5f
        private var curY = screenHeight * 0.45f
        private var statusText = "Gemini Bağlı"
        private var animMode = CursorAnimMode.IDLE
        private var starScale = 1f

        private var tapEffectProgress = 1f
        private var longPressProgress = 0f
        private var swipeAngleRad = 0f
        private var swipeActive = false
        private var swipeProgress = 0f
        private var swipeOriginX = 0f
        private var swipeOriginY = 0f

        private var clockPhase = 0f
        private var tickCount = 0L

        private val trail = ArrayDeque<Pair<Float, Float>>()
        private val maxTrail = 20

        private var moveAnimator: ValueAnimator? = null
        private var actionAnimator: ValueAnimator? = null

        private val loopAnimator = ValueAnimator.ofFloat(0f, (PI * 2.0).toFloat()).apply {
            duration = 2000L
            repeatCount = ValueAnimator.INFINITE
            interpolator = LinearInterpolator()
            addUpdateListener {
                clockPhase = it.animatedValue as Float
                tickCount++
                invalidate()
            }
            start()
        }

        private val starPath = Path()
        private val chevronPath = Path()
        private val starPaint = Paint(Paint.ANTI_ALIAS_FLAG)
        private val glowPaint = Paint(Paint.ANTI_ALIAS_FLAG)
        private val auraRingPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            style = Paint.Style.STROKE
            strokeWidth = 2.4f * density
            strokeCap = Paint.Cap.ROUND
        }
        private val auraMatrix = Matrix()
        private val arcRect = RectF()
        private val borderPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            style = Paint.Style.STROKE
            strokeWidth = 1.5f * density
            color = Color.argb(215, 255, 255, 255)
        }
        private val trailPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            style = Paint.Style.FILL
        }
        private val ribbonPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            style = Paint.Style.STROKE
            strokeCap = Paint.Cap.ROUND
        }
        private val chevronPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            style = Paint.Style.STROKE
            strokeWidth = 2.2f * density
            strokeCap = Paint.Cap.ROUND
            strokeJoin = Paint.Join.ROUND
        }
        private val ripplePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            style = Paint.Style.STROKE
            strokeWidth = 2.4f * density
        }
        private val particlePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            style = Paint.Style.FILL
        }
        private val pillBgPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = Color.argb(232, 16, 16, 20)
        }
        private val pillBorderPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            style = Paint.Style.STROKE
            strokeWidth = 1.0f * density
        }
        private val textPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = Color.parseColor("#F4F4F5")
            textSize = 11.5f * density
            typeface = Typeface.create("sans-serif-medium", Typeface.NORMAL)
        }
        private val pillRect = RectF()

        fun setStatusAndMode(label: String, mode: CursorAnimMode) {
            statusText = label
            animMode = mode
            if (mode != CursorAnimMode.SWIPE_SCROLL) swipeActive = false
            if (mode != CursorAnimMode.LONG_PRESS) longPressProgress = 0f
            invalidate()
        }

        fun playScan(label: String, warning: Boolean) {
            statusText = label
            animMode = if (warning) CursorAnimMode.WARNING else CursorAnimMode.SCANNING
            swipeActive = false
            longPressProgress = 0f
            invalidate()
        }

        fun animateMoveTo(
            targetX: Float,
            targetY: Float,
            label: String,
            mode: CursorAnimMode,
            onEnd: (() -> Unit)?
        ) {
            if (label.isNotBlank()) statusText = label
            animMode = mode
            swipeActive = false
            longPressProgress = 0f
            val startX = curX
            val startY = curY
            val dist = hypot(targetX - startX, targetY - startY)
            val ctrlX = (startX + targetX) / 2f + (targetY - startY) * 0.14f
            val ctrlY = (startY + targetY) / 2f - (targetX - startX) * 0.14f

            moveAnimator?.cancel()
            moveAnimator = ValueAnimator.ofFloat(0f, 1f).apply {
                duration = (200L + (dist * 0.26f).toLong()).coerceIn(200L, 560L)
                interpolator = DecelerateInterpolator(1.8f)
                addUpdateListener { anim ->
                    val t = anim.animatedValue as Float
                    val omt = 1f - t
                    curX = omt * omt * startX + 2 * omt * t * ctrlX + t * t * targetX
                    curY = omt * omt * startY + 2 * omt * t * ctrlY + t * t * targetY
                    if (trail.size >= maxTrail) trail.removeFirst()
                    trail.addLast(curX to curY)
                    invalidate()
                }
                addListener(object : android.animation.AnimatorListenerAdapter() {
                    override fun onAnimationEnd(animation: android.animation.Animator) {
                        trail.clear()
                        invalidate()
                        onEnd?.invoke()
                    }
                })
                start()
            }
        }

        fun playTap(x: Float, y: Float, label: String) {
            animateMoveTo(x, y, label.ifBlank { "Dokunuluyor" }, CursorAnimMode.TAP) {
                actionAnimator?.cancel()
                tapEffectProgress = 0f
                actionAnimator = ValueAnimator.ofFloat(0f, 1f).apply {
                    duration = 540L
                    interpolator = DecelerateInterpolator(1.4f)
                    addUpdateListener { anim ->
                        val f = anim.animatedValue as Float
                        tapEffectProgress = f
                        starScale = if (f < 0.28f) {
                            1f - 0.26f * (f / 0.28f)
                        } else {
                            0.74f + 0.26f * ((f - 0.28f) / 0.72f)
                        }
                        invalidate()
                    }
                    start()
                }
            }
        }

        fun playLongPress(x: Float, y: Float, durationMs: Long, label: String) {
            animateMoveTo(x, y, label.ifBlank { "Basılı tutuluyor" }, CursorAnimMode.LONG_PRESS) {
                actionAnimator?.cancel()
                longPressProgress = 0f
                actionAnimator = ValueAnimator.ofFloat(0f, 1f).apply {
                    duration = durationMs.coerceIn(320L, 3000L)
                    interpolator = LinearInterpolator()
                    addUpdateListener { anim ->
                        longPressProgress = anim.animatedValue as Float
                        starScale = 0.88f + 0.06f * sin(longPressProgress * PI.toFloat() * 4f)
                        invalidate()
                    }
                    addListener(object : android.animation.AnimatorListenerAdapter() {
                        override fun onAnimationEnd(animation: android.animation.Animator) {
                            longPressProgress = 0f
                            starScale = 1f
                            tapEffectProgress = 0f
                            actionAnimator = ValueAnimator.ofFloat(0f, 1f).apply {
                                duration = 380L
                                addUpdateListener { a ->
                                    tapEffectProgress = a.animatedValue as Float
                                    invalidate()
                                }
                                start()
                            }
                        }
                    })
                    start()
                }
            }
        }

        fun playSwipe(x1: Float, y1: Float, x2: Float, y2: Float, durationMs: Long, label: String) {
            swipeOriginX = x1
            swipeOriginY = y1
            swipeAngleRad = atan2(y2 - y1, x2 - x1)
            val resolvedLabel = label.ifBlank {
                val dx = x2 - x1
                val dy = y2 - y1
                if (abs(dy) >= abs(dx)) {
                    if (dy < 0) "Aşağı kaydırılıyor" else "Yukarı kaydırılıyor"
                } else {
                    if (dx < 0) "Sola kaydırılıyor" else "Sağa kaydırılıyor"
                }
            }
            animateMoveTo(x1, y1, resolvedLabel, CursorAnimMode.SWIPE_SCROLL) {
                swipeActive = true
                swipeProgress = 0f
                trail.clear()
                actionAnimator?.cancel()
                actionAnimator = ValueAnimator.ofFloat(0f, 1f).apply {
                    duration = durationMs.coerceIn(220L, 1800L)
                    interpolator = DecelerateInterpolator(1.35f)
                    addUpdateListener { anim ->
                        val t = anim.animatedValue as Float
                        swipeProgress = t
                        curX = x1 + (x2 - x1) * t
                        curY = y1 + (y2 - y1) * t
                        if (trail.size >= maxTrail) trail.removeFirst()
                        trail.addLast(curX to curY)
                        invalidate()
                    }
                    addListener(object : android.animation.AnimatorListenerAdapter() {
                        override fun onAnimationEnd(animation: android.animation.Animator) {
                            swipeActive = false
                            trail.clear()
                            invalidate()
                        }
                    })
                    start()
                }
            }
        }

        fun playTyping(x: Float, y: Float, label: String) {
            animateMoveTo(x, y, label.ifBlank { "Metin yazılıyor" }, CursorAnimMode.TYPING, null)
        }

        override fun onDetachedFromWindow() {
            super.onDetachedFromWindow()
            loopAnimator.cancel()
            moveAnimator?.cancel()
            actionAnimator?.cancel()
        }

        override fun onDraw(canvas: Canvas) {
            super.onDraw(canvas)
            val isWarn = animMode == CursorAnimMode.WARNING

            if (swipeActive && trail.size >= 2) {
                val first = trail.first()
                ribbonPaint.strokeWidth = 7f * density
                ribbonPaint.shader = LinearGradient(
                    first.first, first.second, curX, curY,
                    intArrayOf(
                        Color.argb(0, 56, 189, 248),
                        Color.argb(120, 129, 140, 248),
                        Color.argb(210, 56, 189, 248)
                    ),
                    floatArrayOf(0f, 0.6f, 1f),
                    Shader.TileMode.CLAMP
                )
                canvas.drawLine(first.first, first.second, curX, curY, ribbonPaint)

                val angleDeg = Math.toDegrees(swipeAngleRad.toDouble()).toFloat()
                for (i in 0..2) {
                    val backDist = (26f + i * 16f) * density
                    val cx = curX - cos(swipeAngleRad) * backDist
                    val cy = curY - sin(swipeAngleRad) * backDist
                    val alpha = ((1f - i * 0.28f) * 220 * (1f - swipeProgress * 0.35f)).toInt().coerceIn(0, 255)
                    chevronPaint.color = Color.argb(alpha, 147, 197, 253)
                    canvas.save()
                    canvas.translate(cx, cy)
                    canvas.rotate(angleDeg)
                    val s = 5.5f * density
                    chevronPath.reset()
                    chevronPath.moveTo(-s, -s)
                    chevronPath.lineTo(s * 0.4f, 0f)
                    chevronPath.lineTo(-s, s)
                    canvas.drawPath(chevronPath, chevronPaint)
                    canvas.restore()
                }
            } else {
                val n = trail.size
                trail.forEachIndexed { idx, (tx, ty) ->
                    val ratio = (idx + 1).toFloat() / max(1, n)
                    trailPaint.color = if (isWarn) {
                        Color.argb((ratio * 110).toInt(), 245, 158, 11)
                    } else {
                        Color.argb((ratio * 115).toInt(), 129, 140, 248)
                    }
                    canvas.drawCircle(tx, ty, (2.0f + ratio * 4.8f) * density, trailPaint)
                }
            }

            if (animMode == CursorAnimMode.SCANNING) {
                for (wave in 0..1) {
                    val phase = ((clockPhase / (2f * PI.toFloat())) + wave * 0.5f) % 1f
                    val radius = (14f + phase * 48f) * density
                    val alpha = ((1f - phase) * 195).toInt().coerceIn(0, 255)
                    ripplePaint.color = Color.argb(alpha, 56, 189, 248)
                    ripplePaint.strokeWidth = (2.2f * (1f - phase * 0.5f)) * density
                    canvas.drawCircle(curX, curY, radius, ripplePaint)
                }
            }

            if (animMode == CursorAnimMode.THINKING || animMode == CursorAnimMode.PREPARING) {
                val ringR = (if (animMode == CursorAnimMode.PREPARING) 22f + 4f * sin(clockPhase * 2f) else 23f) * density
                val sweep = SweepGradient(
                    curX, curY,
                    intArrayOf(
                        Color.TRANSPARENT,
                        Color.parseColor("#60A5FA"),
                        Color.parseColor("#A855F7"),
                        Color.parseColor("#38BDF8"),
                        Color.TRANSPARENT
                    ),
                    floatArrayOf(0f, 0.25f, 0.55f, 0.8f, 1f)
                )
                auraMatrix.reset()
                auraMatrix.setRotate(Math.toDegrees(clockPhase.toDouble()).toFloat() * 1.4f, curX, curY)
                sweep.setLocalMatrix(auraMatrix)
                auraRingPaint.shader = sweep
                auraRingPaint.strokeWidth = 2.6f * density
                canvas.drawCircle(curX, curY, ringR, auraRingPaint)
            }

            if (animMode == CursorAnimMode.LONG_PRESS && longPressProgress > 0f) {
                val arcR = 26f * density
                arcRect.set(curX - arcR, curY - arcR, curX + arcR, curY + arcR)
                auraRingPaint.shader = null
                auraRingPaint.color = Color.argb(55, 255, 255, 255)
                auraRingPaint.strokeWidth = 3.2f * density
                canvas.drawArc(arcRect, 0f, 360f, false, auraRingPaint)

                auraRingPaint.color = Color.parseColor("#38BDF8")
                canvas.drawArc(arcRect, -90f, 360f * longPressProgress, false, auraRingPaint)
            }

            if (tapEffectProgress < 1f) {
                val f = tapEffectProgress
                val r1 = (12f + f * 34f) * density
                val a1 = ((1f - f) * 235).toInt().coerceIn(0, 255)
                ripplePaint.color = Color.argb(a1, 56, 189, 248)
                ripplePaint.strokeWidth = 2.5f * density
                canvas.drawCircle(curX, curY, r1, ripplePaint)

                if (f > 0.14f) {
                    val f2 = ((f - 0.14f) / 0.86f).coerceIn(0f, 1f)
                    val r2 = (8f + f2 * 26f) * density
                    val a2 = ((1f - f2) * 180).toInt().coerceIn(0, 255)
                    ripplePaint.color = Color.argb(a2, 168, 85, 247)
                    ripplePaint.strokeWidth = 1.6f * density
                    canvas.drawCircle(curX, curY, r2, ripplePaint)
                }

                val sparkAlpha = ((1f - f) * 240).toInt().coerceIn(0, 255)
                particlePaint.color = Color.argb(sparkAlpha, 191, 219, 254)
                for (i in 0..5) {
                    val ang = (i * (PI / 3.0) + 0.35).toFloat()
                    val dist = (10f + f * 32f) * density
                    val px = curX + cos(ang) * dist
                    val py = curY + sin(ang) * dist
                    val pr = (3.0f * (1f - f * 0.7f)) * density
                    canvas.drawCircle(px, py, pr, particlePaint)
                }
            }

            if (animMode == CursorAnimMode.IDLE) {
                for (i in 0..1) {
                    val ang = clockPhase + i * PI.toFloat()
                    val ox = curX + cos(ang) * 21f * density
                    val oy = curY + sin(ang) * 21f * density
                    particlePaint.color = if (i == 0) Color.argb(150, 96, 165, 250) else Color.argb(135, 192, 132, 252)
                    canvas.drawCircle(ox, oy, 2.1f * density, particlePaint)
                }
            }

            if (animMode == CursorAnimMode.TYPING) {
                val baseX = curX + 20f * density
                val baseY = curY
                ribbonPaint.shader = null
                ribbonPaint.strokeWidth = 2.6f * density
                for (i in 0..2) {
                    val wave = 0.45f + 0.55f * abs(sin(clockPhase * 2.2f + i * 0.9f))
                    val h = (4f + wave * 9f) * density
                    ribbonPaint.color = Color.parseColor(if (i == 1) "#A855F7" else "#60A5FA")
                    val bx = baseX + i * 5.2f * density
                    canvas.drawLine(bx, baseY - h, bx, baseY + h, ribbonPaint)
                }
            }

            val breath = 1f + 0.06f * sin(clockPhase)
            val haloRadius = 25f * density * breath
            glowPaint.shader = RadialGradient(
                curX, curY, haloRadius,
                intArrayOf(
                    if (isWarn) Color.argb(145, 245, 158, 11) else Color.argb(135, 139, 92, 246),
                    if (isWarn) Color.argb(55, 239, 68, 68) else Color.argb(55, 56, 189, 248),
                    Color.TRANSPARENT
                ),
                floatArrayOf(0f, 0.55f, 1f),
                Shader.TileMode.CLAMP
            )
            canvas.drawCircle(curX, curY, haloRadius, glowPaint)

            val r = 14.5f * density * starScale * breath
            val inner = r * 0.28f
            starPath.reset()
            starPath.moveTo(curX, curY - r)
            starPath.quadTo(curX + inner * 0.55f, curY - inner * 0.55f, curX + r, curY)
            starPath.quadTo(curX + inner * 0.55f, curY + inner * 0.55f, curX, curY + r)
            starPath.quadTo(curX - inner * 0.55f, curY + inner * 0.55f, curX - r, curY)
            starPath.quadTo(curX - inner * 0.55f, curY - inner * 0.55f, curX, curY - r)
            starPath.close()

            starPaint.shader = LinearGradient(
                curX - r, curY - r, curX + r, curY + r,
                if (isWarn) {
                    intArrayOf(Color.parseColor("#FBBF24"), Color.parseColor("#F97316"), Color.parseColor("#EF4444"))
                } else {
                    intArrayOf(Color.parseColor("#60A5FA"), Color.parseColor("#A855F7"), Color.parseColor("#38BDF8"))
                },
                floatArrayOf(0f, 0.5f, 1f),
                Shader.TileMode.CLAMP
            )
            canvas.drawPath(starPath, starPaint)
            canvas.drawPath(starPath, borderPaint)

            if (statusText.isNotBlank() && width > 0 && height > 0) {
                val animatedSuffix = when (animMode) {
                    CursorAnimMode.THINKING,
                    CursorAnimMode.SCANNING,
                    CursorAnimMode.PREPARING,
                    CursorAnimMode.TYPING -> {
                        val dots = ((tickCount / 14L) % 4L).toInt()
                        ".".repeat(dots)
                    }
                    else -> ""
                }
                val rawDisplay = statusText + animatedSuffix
                val display = if (rawDisplay.length > 30) rawDisplay.take(29) + "…" else rawDisplay
                val textW = textPaint.measureText(display)
                val padH = 10f * density
                val pillW = textW + padH * 2f + 13f * density
                val pillH = 25f * density
                val minX = 10f * density
                val maxX = max(minX, width - pillW - 10f * density)
                val minY = 36f * density
                val maxY = max(minY, height - pillH - 24f * density)
                val px = (curX - pillW / 2f).coerceIn(minX, maxX)
                val py = (curY + r + 10f * density).coerceIn(minY, maxY)
                pillRect.set(px, py, px + pillW, py + pillH)

                val borderCol = when (animMode) {
                    CursorAnimMode.WARNING -> Color.parseColor("#CCF59E0B")
                    CursorAnimMode.THINKING, CursorAnimMode.PREPARING -> Color.parseColor("#AA8AB4F8")
                    CursorAnimMode.SCANNING, CursorAnimMode.SWIPE_SCROLL -> Color.parseColor("#AA38BDF8")
                    else -> Color.parseColor("#443F3F46")
                }
                pillBorderPaint.color = borderCol
                canvas.drawRoundRect(pillRect, pillH / 2f, pillH / 2f, pillBgPaint)
                canvas.drawRoundRect(pillRect, pillH / 2f, pillH / 2f, pillBorderPaint)

                val dotPulse = (140 + (115 * abs(sin(clockPhase * 1.5f))).toInt()).coerceIn(0, 255)
                val dotColor = when (animMode) {
                    CursorAnimMode.WARNING -> Color.argb(dotPulse, 245, 158, 11)
                    CursorAnimMode.THINKING -> Color.argb(dotPulse, 168, 85, 247)
                    CursorAnimMode.SCANNING, CursorAnimMode.SWIPE_SCROLL -> Color.argb(dotPulse, 56, 189, 248)
                    CursorAnimMode.IDLE -> Color.argb(230, 52, 211, 153)
                    else -> Color.argb(dotPulse, 96, 165, 250)
                }
                trailPaint.color = dotColor
                canvas.drawCircle(px + padH + 3f * density, py + pillH / 2f, 3.3f * density, trailPaint)

                val fm = textPaint.fontMetrics
                val textY = py + pillH / 2f - (fm.ascent + fm.descent) / 2f
                canvas.drawText(display, px + padH + 11f * density, textY, textPaint)
            }
        }
    }
}
