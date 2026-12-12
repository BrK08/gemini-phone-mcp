package com.kreb.geminiphonemcp.overlay

import android.animation.Animator
import android.animation.AnimatorListenerAdapter
import android.animation.ValueAnimator
import android.content.Context
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.LinearGradient
import android.graphics.Paint
import android.graphics.Path
import android.graphics.PixelFormat
import android.graphics.RadialGradient
import android.graphics.Rect
import android.graphics.RectF
import android.graphics.Shader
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
import android.view.KeyEvent
import android.view.MotionEvent
import android.view.View
import android.view.ViewTreeObserver
import android.view.WindowManager
import android.view.animation.AccelerateDecelerateInterpolator
import android.view.animation.DecelerateInterpolator
import android.view.animation.LinearInterpolator
import android.view.inputmethod.EditorInfo
import android.view.inputmethod.InputMethodManager
import android.widget.EditText
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.ProgressBar
import android.widget.TextView
import androidx.core.content.ContextCompat
import androidx.core.view.ViewCompat
import androidx.core.view.WindowInsetsCompat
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
    SCANNING,
    TAP,
    LONG_PRESS,
    SCROLL_DOWN,
    SCROLL_UP,
    SWIPE_HORIZ,
    TYPING,
    COMPLETED,
    SUMMARY,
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
    private var quickOrbParams: WindowManager.LayoutParams? = null
    private var quickBarView: View? = null
    private var quickBarParams: WindowManager.LayoutParams? = null
    private var quickBarLayoutListener: ViewTreeObserver.OnGlobalLayoutListener? = null
    private var barOffsetAnimator: ValueAnimator? = null
    private var lastBarTargetY = 0
    private var keyboardCurrentlyOpen = false

    private var idleAutoHideRunnable: Runnable? = null
    private var summaryDismissRunnable: Runnable? = null
    private var summaryTapDismissRunnable: Runnable? = null

    private val idleHideTimeoutMs = 15000L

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

    private fun clearAllTimers() {
        idleAutoHideRunnable?.let { mainHandler.removeCallbacks(it) }
        idleAutoHideRunnable = null
        summaryDismissRunnable?.let { mainHandler.removeCallbacks(it) }
        summaryDismissRunnable = null
        summaryTapDismissRunnable?.let { mainHandler.removeCallbacks(it) }
        summaryTapDismissRunnable = null
    }

    private fun armIdleAutoHide() {
        idleAutoHideRunnable?.let { mainHandler.removeCallbacks(it) }
        val r = Runnable {
            if (approvalView == null) {
                hideCursorAndKillSwitch()
            }
        }
        idleAutoHideRunnable = r
        mainHandler.postDelayed(r, idleHideTimeoutMs)
    }

    private fun hideCursorAndKillSwitch() {
        clearAllTimers()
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

    fun show() {
        mainHandler.post {
            if (!canDrawOverlays()) return@post
            refreshScreenMetrics()
            clearAllTimers()
            ensureCursorAttachedOnMain()
            showKillSwitch()
            armIdleAutoHide()
        }
    }

    private fun ensureCursorAttachedOnMain() {
        if (cursorView != null || !canDrawOverlays()) return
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

    fun hide() {
        mainHandler.post {
            hideCursorAndKillSwitch()
        }
    }

    fun setStatus(label: String, mode: CursorAnimMode = CursorAnimMode.IDLE) {
        mainHandler.post {
            clearAllTimers()
            if (cursorView == null) {
                refreshScreenMetrics()
                ensureCursorAttachedOnMain()
                showKillSwitch()
            }
            cursorView?.setStatusAndMode(label, mode)
            armIdleAutoHide()
        }
    }

    fun enterThinking() {
        mainHandler.post {
            clearAllTimers()
            if (cursorView == null) {
                refreshScreenMetrics()
                ensureCursorAttachedOnMain()
                showKillSwitch()
            }
            cursorView?.setStatusAndMode("Düşünüyor...", CursorAnimMode.THINKING)
            armIdleAutoHide()
        }
    }

    fun showTaskSummary(summaryText: String) {
        mainHandler.post {
            clearAllTimers()
            if (cursorView == null) {
                refreshScreenMetrics()
                ensureCursorAttachedOnMain()
                showKillSwitch()
            }
            val clean = summaryText.trim().replace(Regex("\\s+"), " ").take(105)
            cursorView?.setSummary(clean.ifBlank { "Görev tamamlandı." })

            val autoHide = Runnable {
                hideCursorAndKillSwitch()
            }
            summaryDismissRunnable = autoHide
            mainHandler.postDelayed(autoHide, 15000L)
        }
    }

    fun dismissSummaryAfterTap() {
        mainHandler.post {
            if (summaryTapDismissRunnable != null) return@post
            val r = Runnable {
                hideCursorAndKillSwitch()
            }
            summaryTapDismissRunnable = r
            mainHandler.postDelayed(r, 5000L)
        }
    }

    fun playScanning(label: String = "Ekran taranıyor", warning: Boolean = false) {
        mainHandler.post {
            clearAllTimers()
            if (cursorView == null) {
                refreshScreenMetrics()
                ensureCursorAttachedOnMain()
                showKillSwitch()
            }
            cursorView?.playScan(label, warning)
            armIdleAutoHide()
        }
    }

    fun playTapPulse(x: Float, y: Float, label: String = "") {
        mainHandler.post {
            clearAllTimers()
            if (cursorView == null) {
                refreshScreenMetrics()
                ensureCursorAttachedOnMain()
                showKillSwitch()
            }
            cursorView?.playTap(x, y, label, null)
            armIdleAutoHide()
        }
    }

    suspend fun playTapAndAwaitArrival(x: Float, y: Float, label: String = "") {
        val arrived = CompletableDeferred<Unit>()
        mainHandler.post {
            if (!canDrawOverlays()) {
                arrived.complete(Unit)
                return@post
            }
            clearAllTimers()
            refreshScreenMetrics()
            ensureCursorAttachedOnMain()
            showKillSwitch()
            val v = cursorView
            if (v == null) {
                arrived.complete(Unit)
            } else {
                v.playTap(x, y, label) {
                    if (!arrived.isCompleted) arrived.complete(Unit)
                }
            }
            armIdleAutoHide()
        }
        arrived.await()
    }

    fun playLongPress(x: Float, y: Float, durationMs: Long, label: String = "") {
        mainHandler.post {
            clearAllTimers()
            if (cursorView == null) {
                refreshScreenMetrics()
                ensureCursorAttachedOnMain()
                showKillSwitch()
            }
            cursorView?.playLongPress(x, y, durationMs, label, null)
            armIdleAutoHide()
        }
    }

    suspend fun playLongPressAndAwaitArrival(x: Float, y: Float, durationMs: Long, label: String = "") {
        val arrived = CompletableDeferred<Unit>()
        mainHandler.post {
            if (!canDrawOverlays()) {
                arrived.complete(Unit)
                return@post
            }
            clearAllTimers()
            refreshScreenMetrics()
            ensureCursorAttachedOnMain()
            showKillSwitch()
            val v = cursorView
            if (v == null) {
                arrived.complete(Unit)
            } else {
                v.playLongPress(x, y, durationMs, label) {
                    if (!arrived.isCompleted) arrived.complete(Unit)
                }
            }
            armIdleAutoHide()
        }
        arrived.await()
    }

    fun playSwipe(x1: Float, y1: Float, x2: Float, y2: Float, durationMs: Long, label: String = "") {
        mainHandler.post {
            clearAllTimers()
            if (cursorView == null) {
                refreshScreenMetrics()
                ensureCursorAttachedOnMain()
                showKillSwitch()
            }
            cursorView?.playSwipe(x1, y1, x2, y2, durationMs, label, null)
            armIdleAutoHide()
        }
    }

    suspend fun playSwipeAndAwaitArrival(
        x1: Float,
        y1: Float,
        x2: Float,
        y2: Float,
        durationMs: Long,
        label: String = ""
    ) {
        val arrived = CompletableDeferred<Unit>()
        mainHandler.post {
            if (!canDrawOverlays()) {
                arrived.complete(Unit)
                return@post
            }
            clearAllTimers()
            refreshScreenMetrics()
            ensureCursorAttachedOnMain()
            showKillSwitch()
            val v = cursorView
            if (v == null) {
                arrived.complete(Unit)
            } else {
                v.playSwipe(x1, y1, x2, y2, durationMs, label) {
                    if (!arrived.isCompleted) arrived.complete(Unit)
                }
            }
            armIdleAutoHide()
        }
        arrived.await()
    }

    fun playTyping(x: Float, y: Float, label: String = "Metin yazılıyor") {
        mainHandler.post {
            clearAllTimers()
            if (cursorView == null) {
                refreshScreenMetrics()
                ensureCursorAttachedOnMain()
                showKillSwitch()
            }
            cursorView?.playTyping(x, y, label)
            armIdleAutoHide()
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
                                duration = 240L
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
                quickOrbParams = params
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
            quickOrbParams = null
        }
    }

    fun openQuickBar() {
        mainHandler.post {
            if (!canDrawOverlays()) return@post
            refreshScreenMetrics()
            if (quickBarView != null) return@post

            lastBarTargetY = 0
            keyboardCurrentlyOpen = false

            lateinit var input: EditText
            val outer = object : LinearLayout(context) {
                override fun dispatchKeyEvent(event: KeyEvent?): Boolean {
                    if (event?.keyCode == KeyEvent.KEYCODE_BACK && event.action == KeyEvent.ACTION_UP) {
                        if (keyboardCurrentlyOpen) {
                            hideSoftKeyboard(this)
                            input.clearFocus()
                            animateQuickBarY(0)
                            keyboardCurrentlyOpen = false
                            return true
                        } else {
                            closeQuickBar()
                            return true
                        }
                    }
                    return super.dispatchKeyEvent(event)
                }

                override fun onTouchEvent(event: MotionEvent?): Boolean {
                    if (event?.action == MotionEvent.ACTION_OUTSIDE) {
                        if (keyboardCurrentlyOpen) {
                            hideSoftKeyboard(this)
                            input.clearFocus()
                            animateQuickBarY(0)
                            keyboardCurrentlyOpen = false
                        } else {
                            closeQuickBar()
                        }
                        return true
                    }
                    return super.onTouchEvent(event)
                }
            }.apply {
                orientation = LinearLayout.VERTICAL
                setPadding(dp(12), dp(8), dp(12), dp(12))
                isFocusable = true
                isFocusableInTouchMode = true
            }

            val chipsRow = LinearLayout(context).apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = Gravity.START or Gravity.CENTER_VERTICAL
                layoutParams = LinearLayout.LayoutParams(
                    LinearLayout.LayoutParams.MATCH_PARENT,
                    LinearLayout.LayoutParams.WRAP_CONTENT
                ).apply { bottomMargin = dp(8) }
            }

            fun makeQuickChip(label: String, highlighted: Boolean = false, onClick: () -> Unit): TextView {
                val bg = GradientDrawable().apply {
                    shape = GradientDrawable.RECTANGLE
                    cornerRadius = dp(999).toFloat()
                    setColor(if (highlighted) Color.parseColor("#E61D2F4A") else Color.parseColor("#EE16161B"))
                    setStroke(dp(1), if (highlighted) Color.parseColor("#60A5FA") else Color.parseColor("#32323C"))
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
                val mcp = isMcpPrefixEnabled?.invoke() ?: true
                closeQuickBar()
                onSendToOfficialGemini?.invoke("Şu anki ekranımı oku ve ne gördüğünü özetle.", mcp)
            })

            chipsRow.addView(makeQuickChip("Spotify'ı aç") {
                val mcp = isMcpPrefixEnabled?.invoke() ?: true
                closeQuickBar()
                onSendToOfficialGemini?.invoke("Spotify'ı aç ve beğenilen şarkılarımdan ilk 10 tanesini söyle.", mcp)
            })

            var mcpOn = isMcpPrefixEnabled?.invoke() ?: true
            lateinit var mcpChip: TextView
            mcpChip = makeQuickChip(if (mcpOn) "@MCP Açık" else "@MCP", mcpOn) {
                mcpOn = !mcpOn
                onToggleMcpPrefix?.invoke(mcpOn)
                mcpChip.text = if (mcpOn) "@MCP Açık" else "@MCP"
                mcpChip.setTextColor(if (mcpOn) Color.parseColor("#BFDBFE") else Color.parseColor("#A1A1AA"))
                mcpChip.background = GradientDrawable().apply {
                    shape = GradientDrawable.RECTANGLE
                    cornerRadius = dp(999).toFloat()
                    setColor(if (mcpOn) Color.parseColor("#E61D2F4A") else Color.parseColor("#EE16161B"))
                    setStroke(dp(1), if (mcpOn) Color.parseColor("#60A5FA") else Color.parseColor("#32323C"))
                }
            }
            chipsRow.addView(mcpChip)
            outer.addView(chipsRow)

            val dock = GeminiLuminousDock(context).apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = Gravity.CENTER_VERTICAL
                setPadding(dp(14), dp(10), dp(10), dp(10))
                elevation = dp(18).toFloat()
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
                    chipsRow.visibility = if (chipsRow.visibility == View.VISIBLE) View.GONE else View.VISIBLE
                }
            }
            dock.addView(plusBtn)

            input = EditText(context).apply {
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
                val mcp = isMcpPrefixEnabled?.invoke() ?: true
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

            val closeRow = LinearLayout(context).apply {
                gravity = Gravity.CENTER
                layoutParams = LinearLayout.LayoutParams(
                    LinearLayout.LayoutParams.MATCH_PARENT,
                    LinearLayout.LayoutParams.WRAP_CONTENT
                ).apply { topMargin = dp(4) }
                addView(TextView(context).apply {
                    text = "Kapat"
                    setTextColor(Color.parseColor("#A1A1AA"))
                    textSize = 11.5f
                    setPadding(dp(16), dp(2), dp(16), dp(2))
                    setOnClickListener { closeQuickBar() }
                })
            }

            outer.addView(dock)
            outer.addView(closeRow)

            val params = WindowManager.LayoutParams(
                WindowManager.LayoutParams.MATCH_PARENT,
                WindowManager.LayoutParams.WRAP_CONTENT,
                overlayWindowType(),
                WindowManager.LayoutParams.FLAG_NOT_TOUCH_MODAL or
                    WindowManager.LayoutParams.FLAG_WATCH_OUTSIDE_TOUCH,
                PixelFormat.TRANSLUCENT
            ).apply {
                gravity = Gravity.BOTTOM or Gravity.CENTER_HORIZONTAL
                y = 0
                softInputMode = WindowManager.LayoutParams.SOFT_INPUT_ADJUST_RESIZE or
                    WindowManager.LayoutParams.SOFT_INPUT_STATE_HIDDEN
            }

            fun syncBarWithKeyboard(insetsOverride: WindowInsetsCompat? = null) {
                val view = quickBarView ?: return
                val p = quickBarParams ?: return
                refreshScreenMetrics()

                val rootInsets = insetsOverride ?: ViewCompat.getRootWindowInsets(view)
                val imeFromInsets = rootInsets?.getInsets(WindowInsetsCompat.Type.ime())?.bottom ?: 0
                val imeVisibleFlag = rootInsets?.isVisible(WindowInsetsCompat.Type.ime()) ?: false

                val visibleFrame = Rect()
                view.getWindowVisibleDisplayFrame(visibleFrame)
                val frameDiff = if (visibleFrame.bottom > 0 && visibleFrame.bottom < screenHeight) {
                    screenHeight - visibleFrame.bottom
                } else 0
                val imeFromFrame = if (frameDiff > dp(140)) frameDiff else 0

                val detectedIme = max(imeFromInsets, imeFromFrame)
                val isKbOpen = imeVisibleFlag || detectedIme > dp(140)
                keyboardCurrentlyOpen = isKbOpen

                if (!isKbOpen) {
                    if (lastBarTargetY != 0 || p.y != 0) {
                        animateQuickBarY(0)
                    }
                    return
                }

                val loc = IntArray(2)
                view.getLocationOnScreen(loc)
                val currentBottom = loc[1] + view.height
                val desiredBottom = screenHeight - detectedIme
                val overlap = currentBottom - desiredBottom

                if (abs(overlap) > dp(8)) {
                    val targetY = (p.y + overlap).coerceIn(0, (screenHeight * 0.62f).toInt())
                    animateQuickBarY(targetY)
                }
            }

            ViewCompat.setOnApplyWindowInsetsListener(outer) { _, insets ->
                syncBarWithKeyboard(insets)
                insets
            }

            val layoutListener = ViewTreeObserver.OnGlobalLayoutListener {
                syncBarWithKeyboard(null)
            }
            outer.viewTreeObserver.addOnGlobalLayoutListener(layoutListener)
            quickBarLayoutListener = layoutListener

            fun focusInputAndShowKeyboard() {
                input.requestFocus()
                try {
                    val imm = context.getSystemService(Context.INPUT_METHOD_SERVICE) as InputMethodManager
                    imm.showSoftInput(input, InputMethodManager.SHOW_IMPLICIT)
                } catch (_: Exception) {}
                mainHandler.postDelayed({ syncBarWithKeyboard(null) }, 160L)
                mainHandler.postDelayed({ syncBarWithKeyboard(null) }, 380L)
            }

            input.setOnClickListener { focusInputAndShowKeyboard() }
            input.setOnFocusChangeListener { _, hasFocus ->
                if (hasFocus) {
                    focusInputAndShowKeyboard()
                } else {
                    mainHandler.postDelayed({ syncBarWithKeyboard(null) }, 180L)
                }
            }

            try {
                quickOrbView?.visibility = View.INVISIBLE
                wm.addView(outer, params)
                quickBarView = outer
                quickBarParams = params
                outer.requestFocus()
            } catch (_: Exception) {}
        }
    }

    private fun animateQuickBarY(targetY: Int) {
        val view = quickBarView ?: return
        val params = quickBarParams ?: return
        if (lastBarTargetY == targetY && params.y == targetY) return
        lastBarTargetY = targetY
        barOffsetAnimator?.cancel()
        val startY = params.y
        if (abs(targetY - startY) <= dp(4)) {
            params.y = targetY
            try { wm.updateViewLayout(view, params) } catch (_: Exception) {}
            return
        }
        barOffsetAnimator = ValueAnimator.ofInt(startY, targetY).apply {
            duration = 180L
            interpolator = DecelerateInterpolator()
            addUpdateListener { anim ->
                val curView = quickBarView ?: return@addUpdateListener
                val curParams = quickBarParams ?: return@addUpdateListener
                curParams.y = anim.animatedValue as Int
                try { wm.updateViewLayout(curView, curParams) } catch (_: Exception) {}
            }
            start()
        }
    }

    private fun hideSoftKeyboard(view: View) {
        try {
            val imm = context.getSystemService(Context.INPUT_METHOD_SERVICE) as InputMethodManager
            imm.hideSoftInputFromWindow(view.windowToken, 0)
        } catch (_: Exception) {}
    }

    fun closeQuickBar() {
        mainHandler.post {
            barOffsetAnimator?.cancel()
            barOffsetAnimator = null
            quickBarView?.let { v ->
                hideSoftKeyboard(v)
                quickBarLayoutListener?.let { listener ->
                    try { v.viewTreeObserver.removeOnGlobalLayoutListener(listener) } catch (_: Exception) {}
                }
                try { wm.removeView(v) } catch (_: Exception) {}
            }
            quickBarLayoutListener = null
            quickBarView = null
            quickBarParams = null
            lastBarTargetY = 0
            keyboardCurrentlyOpen = false
            quickOrbView?.visibility = View.VISIBLE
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
            clearAllTimers()
            if (!canDrawOverlays()) {
                deferred.complete(ApprovalDecision.DENY)
                return@post
            }
            refreshScreenMetrics()
            ensureCursorAttachedOnMain()
            showKillSwitch()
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
                addListener(object : AnimatorListenerAdapter() {
                    override fun onAnimationEnd(animation: Animator) {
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
        cursorView?.setStatusAndMode("Düşünüyor...", CursorAnimMode.THINKING)
        armIdleAutoHide()
    }

    // Ekranı dolduran ayrı "Durdur" butonu yerine sade bir acil durdurma noktası
    private fun showKillSwitch() {
        if (killSwitchView != null || !canDrawOverlays()) return
        val dotBtn = View(context).apply {
            background = GradientDrawable().apply {
                shape = GradientDrawable.OVAL
                setColor(Color.parseColor("#33F87171"))
                setStroke(dp(1), Color.parseColor("#99F87171"))
            }
            alpha = 0.72f
        }

        val size = dp(18)
        val params = WindowManager.LayoutParams(
            size,
            size,
            overlayWindowType(),
            WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or
                WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN,
            PixelFormat.TRANSLUCENT
        ).apply {
            gravity = Gravity.TOP or Gravity.END
            x = dp(6)
            y = (screenHeight * 0.16f).toInt()
        }

        dotBtn.setOnClickListener { onKillSwitch() }

        try {
            wm.addView(dotBtn, params)
            killSwitchView = dotBtn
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
        private var summaryLine1 = ""
        private var summaryLine2 = ""
        private var animMode = CursorAnimMode.IDLE
        private var starScale = 1f

        private var tapEffectProgress = 1f
        private var longPressProgress = 0f
        private var longPressActive = false
        private var swipeAngleRad = 0f
        private var swipeActive = false
        private var swipeProgress = 0f
        private var tickDrawProgress = 0f

        private var clockPhase = 0f

        private val trail = ArrayDeque<Pair<Float, Float>>()
        private val maxTrail = 18

        private var moveAnimator: ValueAnimator? = null
        private var actionAnimator: ValueAnimator? = null
        private var pendingMoveCallback: (() -> Unit)? = null

        private val loopAnimator = ValueAnimator.ofFloat(0f, (PI * 2.0).toFloat()).apply {
            duration = 2200L
            repeatCount = ValueAnimator.INFINITE
            interpolator = LinearInterpolator()
            addUpdateListener {
                clockPhase = it.animatedValue as Float
                invalidate()
            }
            start()
        }

        private val starPath = Path()
        private val scrollIconPath = Path()
        private val checkPath = Path()
        private val starPaint = Paint(Paint.ANTI_ALIAS_FLAG)
        private val glowPaint = Paint(Paint.ANTI_ALIAS_FLAG)
        private val shapeStrokePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            style = Paint.Style.STROKE
            strokeWidth = 2.4f * density
            strokeCap = Paint.Cap.ROUND
            strokeJoin = Paint.Join.ROUND
        }
        private val holdTrackPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            style = Paint.Style.STROKE
            strokeWidth = 3.2f * density
            color = Color.argb(65, 255, 255, 255)
        }
        private val holdFillPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            style = Paint.Style.FILL
        }
        private val holdArcPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            style = Paint.Style.STROKE
            strokeWidth = 3.8f * density
            strokeCap = Paint.Cap.ROUND
        }
        private val borderPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            style = Paint.Style.STROKE
            strokeWidth = 1.5f * density
            color = Color.argb(215, 255, 255, 255)
        }
        private val trailPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            style = Paint.Style.FILL
        }
        private val ripplePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            style = Paint.Style.STROKE
            strokeWidth = 2.4f * density
        }
        private val particlePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            style = Paint.Style.FILL
        }
        private val pillBgPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = Color.argb(238, 16, 16, 20)
        }
        private val pillBorderPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            style = Paint.Style.STROKE
            strokeWidth = 1.1f * density
        }
        private val textPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = Color.parseColor("#F4F4F5")
            textSize = 11.5f * density
            typeface = Typeface.create("sans-serif-medium", Typeface.NORMAL)
        }
        private val summaryPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = Color.parseColor("#E4E4E7")
            textSize = 11.5f * density
            typeface = Typeface.create("sans-serif", Typeface.NORMAL)
        }
        private val pillRect = RectF()
        private val scrollTrackRect = RectF()
        private val holdArcRect = RectF()

        private fun flushPendingMoveCallback() {
            val cb = pendingMoveCallback
            pendingMoveCallback = null
            cb?.invoke()
        }

        fun setStatusAndMode(label: String, mode: CursorAnimMode) {
            statusText = label
            summaryLine1 = ""
            summaryLine2 = ""
            animMode = mode
            if (mode != CursorAnimMode.SCROLL_DOWN && mode != CursorAnimMode.SCROLL_UP && mode != CursorAnimMode.SWIPE_HORIZ) {
                swipeActive = false
            }
            if (mode != CursorAnimMode.LONG_PRESS) {
                longPressActive = false
                longPressProgress = 0f
                starScale = 1f
            }
            if (mode != CursorAnimMode.COMPLETED) {
                tickDrawProgress = 0f
            }
            invalidate()
        }

        fun setSummary(summary: String) {
            statusText = "Tamamlandı"
            animMode = CursorAnimMode.COMPLETED
            swipeActive = false
            longPressActive = false
            longPressProgress = 0f
            starScale = 1f
            tickDrawProgress = 0f

            actionAnimator?.cancel()
            actionAnimator = ValueAnimator.ofFloat(0f, 1f).apply {
                duration = 380L
                interpolator = DecelerateInterpolator()
                addUpdateListener { anim ->
                    tickDrawProgress = anim.animatedValue as Float
                    invalidate()
                }
                start()
            }

            val words = summary.trim().split(Regex("\\s+")).filter { it.isNotBlank() }
            val maxCharsPerLine = 34
            val l1 = StringBuilder()
            val l2 = StringBuilder()
            var onSecond = false
            for (w in words) {
                if (!onSecond) {
                    if (l1.length + w.length + (if (l1.isEmpty()) 0 else 1) <= maxCharsPerLine) {
                        if (l1.isNotEmpty()) l1.append(" ")
                        l1.append(w)
                    } else {
                        onSecond = true
                        l2.append(w)
                    }
                } else {
                    if (l2.length + w.length + (if (l2.isEmpty()) 0 else 1) <= maxCharsPerLine) {
                        if (l2.isNotEmpty()) l2.append(" ")
                        l2.append(w)
                    } else {
                        break
                    }
                }
            }
            summaryLine1 = l1.toString()
            summaryLine2 = l2.toString()
            invalidate()
        }

        fun playScan(label: String, warning: Boolean) {
            statusText = label
            summaryLine1 = ""
            summaryLine2 = ""
            animMode = if (warning) CursorAnimMode.WARNING else CursorAnimMode.SCANNING
            swipeActive = false
            longPressActive = false
            longPressProgress = 0f
            starScale = 1f
            tickDrawProgress = 0f
            invalidate()
        }

        fun animateMoveTo(
            targetX: Float,
            targetY: Float,
            label: String,
            mode: CursorAnimMode,
            onEnd: (() -> Unit)?
        ) {
            moveAnimator?.cancel()
            flushPendingMoveCallback()

            if (label.isNotBlank()) statusText = label
            summaryLine1 = ""
            summaryLine2 = ""
            animMode = mode
            if (mode != CursorAnimMode.SCROLL_DOWN && mode != CursorAnimMode.SCROLL_UP && mode != CursorAnimMode.SWIPE_HORIZ) {
                swipeActive = false
            }
            longPressActive = false
            longPressProgress = 0f
            starScale = 1f
            tickDrawProgress = 0f

            val startX = curX
            val startY = curY
            val dist = hypot(targetX - startX, targetY - startY)
            if (dist < 4f) {
                curX = targetX
                curY = targetY
                trail.clear()
                invalidate()
                onEnd?.invoke()
                return
            }

            val ctrlX = (startX + targetX) / 2f + (targetY - startY) * 0.10f
            val ctrlY = (startY + targetY) / 2f - (targetX - startX) * 0.10f
            pendingMoveCallback = onEnd

            moveAnimator = ValueAnimator.ofFloat(0f, 1f).apply {
                duration = (400L + (dist * 0.50f).toLong()).coerceIn(400L, 960L)
                interpolator = AccelerateDecelerateInterpolator()
                addUpdateListener { anim ->
                    val t = anim.animatedValue as Float
                    val omt = 1f - t
                    curX = omt * omt * startX + 2 * omt * t * ctrlX + t * t * targetX
                    curY = omt * omt * startY + 2 * omt * t * ctrlY + t * t * targetY
                    if (trail.size >= maxTrail) trail.removeFirst()
                    trail.addLast(curX to curY)
                    invalidate()
                }
                addListener(object : AnimatorListenerAdapter() {
                    override fun onAnimationEnd(animation: Animator) {
                        trail.clear()
                        invalidate()
                        flushPendingMoveCallback()
                    }
                })
                start()
            }
        }

        fun playTap(x: Float, y: Float, label: String, onArrived: (() -> Unit)?) {
            animateMoveTo(x, y, label.ifBlank { "Dokunuluyor" }, CursorAnimMode.TAP) {
                onArrived?.invoke()
                actionAnimator?.cancel()
                tapEffectProgress = 0f
                actionAnimator = ValueAnimator.ofFloat(0f, 1f).apply {
                    duration = 640L
                    interpolator = DecelerateInterpolator(1.3f)
                    addUpdateListener { anim ->
                        val f = anim.animatedValue as Float
                        tapEffectProgress = f
                        starScale = if (f < 0.28f) {
                            1f - 0.24f * (f / 0.28f)
                        } else {
                            0.76f + 0.24f * ((f - 0.28f) / 0.72f)
                        }
                        invalidate()
                    }
                    start()
                }
            }
        }

        fun playLongPress(x: Float, y: Float, durationMs: Long, label: String, onArrived: (() -> Unit)?) {
            animateMoveTo(x, y, label.ifBlank { "Basılı tutuluyor" }, CursorAnimMode.LONG_PRESS) {
                onArrived?.invoke()
                actionAnimator?.cancel()
                longPressActive = true
                longPressProgress = 0f
                val holdMs = durationMs.coerceIn(450L, 3000L)
                actionAnimator = ValueAnimator.ofFloat(0f, 1f).apply {
                    duration = holdMs
                    interpolator = DecelerateInterpolator(1.05f)
                    addUpdateListener { anim ->
                        val p = anim.animatedValue as Float
                        longPressProgress = p
                        val pressPhase = (p / 0.22f).coerceIn(0f, 1f)
                        starScale = 1f - 0.24f * pressPhase
                        invalidate()
                    }
                    addListener(object : AnimatorListenerAdapter() {
                        override fun onAnimationEnd(animation: Animator) {
                            if (!longPressActive) return
                            longPressActive = false
                            longPressProgress = 0f
                            tapEffectProgress = 0f
                            actionAnimator = ValueAnimator.ofFloat(0f, 1f).apply {
                                duration = 420L
                                interpolator = DecelerateInterpolator(1.4f)
                                addUpdateListener { a ->
                                    val f = a.animatedValue as Float
                                    tapEffectProgress = f
                                    starScale = if (f < 0.35f) {
                                        0.76f + 0.38f * (f / 0.35f)
                                    } else {
                                        1.14f - 0.14f * ((f - 0.35f) / 0.65f)
                                    }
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

        fun playSwipe(
            x1: Float,
            y1: Float,
            x2: Float,
            y2: Float,
            durationMs: Long,
            label: String,
            onArrived: (() -> Unit)?
        ) {
            swipeAngleRad = atan2(y2 - y1, x2 - x1)
            val dx = x2 - x1
            val dy = y2 - y1
            val dirMode = if (abs(dy) >= abs(dx)) {
                if (dy < 0) CursorAnimMode.SCROLL_DOWN else CursorAnimMode.SCROLL_UP
            } else {
                CursorAnimMode.SWIPE_HORIZ
            }
            val resolvedLabel = label.ifBlank {
                when (dirMode) {
                    CursorAnimMode.SCROLL_DOWN -> "Aşağı kaydırılıyor"
                    CursorAnimMode.SCROLL_UP -> "Yukarı kaydırılıyor"
                    else -> if (dx < 0) "Sola kaydırılıyor" else "Sağa kaydırılıyor"
                }
            }
            animateMoveTo(x1, y1, resolvedLabel, dirMode) {
                onArrived?.invoke()
                swipeActive = true
                swipeProgress = 0f
                trail.clear()
                actionAnimator?.cancel()
                val actualDuration = max(durationMs, 620L).coerceIn(620L, 2000L)
                actionAnimator = ValueAnimator.ofFloat(0f, 1f).apply {
                    duration = actualDuration
                    interpolator = AccelerateDecelerateInterpolator()
                    addUpdateListener { anim ->
                        val t = anim.animatedValue as Float
                        swipeProgress = t
                        curX = x1 + (x2 - x1) * t
                        curY = y1 + (y2 - y1) * t
                        if (trail.size >= maxTrail) trail.removeFirst()
                        trail.addLast(curX to curY)
                        invalidate()
                    }
                    addListener(object : AnimatorListenerAdapter() {
                        override fun onAnimationEnd(animation: Animator) {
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
            flushPendingMoveCallback()
        }

        override fun onDraw(canvas: Canvas) {
            super.onDraw(canvas)
            val isWarn = animMode == CursorAnimMode.WARNING
            val isCompleted = animMode == CursorAnimMode.COMPLETED
            val isScrollShape = animMode == CursorAnimMode.SCROLL_DOWN ||
                animMode == CursorAnimMode.SCROLL_UP ||
                animMode == CursorAnimMode.SWIPE_HORIZ

            val n = trail.size
            trail.forEachIndexed { idx, (tx, ty) ->
                val ratio = (idx + 1).toFloat() / max(1, n)
                trailPaint.color = if (isWarn) {
                    Color.argb((ratio * 95).toInt(), 245, 158, 11)
                } else {
                    Color.argb((ratio * 95).toInt(), 129, 140, 248)
                }
                canvas.drawCircle(tx, ty, (1.8f + ratio * 3.8f) * density, trailPaint)
            }

            if (animMode == CursorAnimMode.SCANNING) {
                for (wave in 0..1) {
                    val phase = ((clockPhase / (2f * PI.toFloat())) + wave * 0.5f) % 1f
                    val radius = (14f + phase * 42f) * density
                    val alpha = ((1f - phase) * 175).toInt().coerceIn(0, 255)
                    ripplePaint.color = Color.argb(alpha, 56, 189, 248)
                    ripplePaint.strokeWidth = 2.0f * density
                    canvas.drawCircle(curX, curY, radius, ripplePaint)
                }
            }

            if (longPressActive && longPressProgress > 0f) {
                val gaugeR = 25f * density
                val innerFillR = gaugeR * (0.35f + 0.65f * longPressProgress)
                holdFillPaint.color = Color.argb((25 + 65 * longPressProgress).toInt(), 56, 189, 248)
                canvas.drawCircle(curX, curY, innerFillR, holdFillPaint)

                holdArcRect.set(curX - gaugeR, curY - gaugeR, curX + gaugeR, curY + gaugeR)
                canvas.drawArc(holdArcRect, 0f, 360f, false, holdTrackPaint)

                holdArcPaint.shader = LinearGradient(
                    curX - gaugeR, curY - gaugeR, curX + gaugeR, curY + gaugeR,
                    intArrayOf(
                        Color.parseColor("#60A5FA"),
                        Color.parseColor("#38BDF8"),
                        Color.parseColor("#A855F7")
                    ),
                    floatArrayOf(0f, 0.55f, 1f),
                    Shader.TileMode.CLAMP
                )
                canvas.drawArc(holdArcRect, -90f, 360f * longPressProgress, false, holdArcPaint)
            }

            if (tapEffectProgress < 1f) {
                val f = tapEffectProgress
                val r1 = (12f + f * 32f) * density
                val a1 = ((1f - f) * 220).toInt().coerceIn(0, 255)
                ripplePaint.color = Color.argb(a1, 56, 189, 248)
                ripplePaint.strokeWidth = 2.2f * density
                canvas.drawCircle(curX, curY, r1, ripplePaint)

                val sparkAlpha = ((1f - f) * 210).toInt().coerceIn(0, 255)
                particlePaint.color = Color.argb(sparkAlpha, 191, 219, 254)
                for (i in 0..3) {
                    val ang = (i * (PI / 2.0) + 0.4).toFloat()
                    val dist = (10f + f * 26f) * density
                    canvas.drawCircle(
                        curX + cos(ang) * dist,
                        curY + sin(ang) * dist,
                        2.5f * density * (1f - f * 0.6f),
                        particlePaint
                    )
                }
            }

            val breath = if (longPressActive || isCompleted) 1f else 1f + 0.05f * sin(clockPhase)
            val haloRadius = (if (longPressActive) 28f + 5f * longPressProgress else 23f) * density * breath
            glowPaint.shader = RadialGradient(
                curX, curY, haloRadius,
                intArrayOf(
                    if (isCompleted) Color.argb(135, 52, 211, 153)
                    else if (isWarn) Color.argb(135, 245, 158, 11)
                    else Color.argb(120, 139, 92, 246),
                    if (isCompleted) Color.argb(45, 16, 185, 129)
                    else if (isWarn) Color.argb(45, 239, 68, 68)
                    else Color.argb(45, 56, 189, 248),
                    Color.TRANSPARENT
                ),
                floatArrayOf(0f, 0.55f, 1f),
                Shader.TileMode.CLAMP
            )
            canvas.drawCircle(curX, curY, haloRadius, glowPaint)

            if (isCompleted) {
                val badgeR = 16.5f * density
                trailPaint.color = Color.parseColor("#E6102A22")
                canvas.drawCircle(curX, curY, badgeR, trailPaint)

                shapeStrokePaint.shader = null
                shapeStrokePaint.color = Color.parseColor("#34D399")
                shapeStrokePaint.strokeWidth = 2.2f * density
                canvas.drawCircle(curX, curY, badgeR, shapeStrokePaint)

                val p1x = curX - 6.5f * density
                val p1y = curY + 0.5f * density
                val p2x = curX - 1.5f * density
                val p2y = curY + 5.5f * density
                val p3x = curX + 7.5f * density
                val p3y = curY - 5.0f * density

                val prog = tickDrawProgress.coerceIn(0f, 1f)
                checkPath.reset()
                if (prog <= 0.42f) {
                    val t = prog / 0.42f
                    checkPath.moveTo(p1x, p1y)
                    checkPath.lineTo(p1x + (p2x - p1x) * t, p1y + (p2y - p1y) * t)
                } else {
                    val t = (prog - 0.42f) / 0.58f
                    checkPath.moveTo(p1x, p1y)
                    checkPath.lineTo(p2x, p2y)
                    checkPath.lineTo(p2x + (p3x - p2x) * t, p2y + (p3y - p2y) * t)
                }
                shapeStrokePaint.color = Color.parseColor("#A7F3D0")
                shapeStrokePaint.strokeWidth = 2.8f * density
                canvas.drawPath(checkPath, shapeStrokePaint)
            } else if (isScrollShape) {
                val wHalf = 11f * density
                val hHalf = 18f * density
                scrollTrackRect.set(curX - wHalf, curY - hHalf, curX + wHalf, curY + hHalf)
                trailPaint.color = Color.argb(235, 18, 18, 24)
                canvas.drawRoundRect(scrollTrackRect, wHalf, wHalf, trailPaint)

                shapeStrokePaint.color = Color.parseColor("#8AB4F8")
                shapeStrokePaint.strokeWidth = 1.7f * density
                canvas.drawRoundRect(scrollTrackRect, wHalf, wHalf, shapeStrokePaint)

                val thumbTravel = hHalf - 6f * density
                val thumbY = if (animMode == CursorAnimMode.SCROLL_DOWN) {
                    curY - thumbTravel * 0.4f + (if (swipeActive) swipeProgress else ((clockPhase / (2f * PI.toFloat())) % 1f)) * (thumbTravel * 0.8f)
                } else {
                    curY + thumbTravel * 0.4f - (if (swipeActive) swipeProgress else ((clockPhase / (2f * PI.toFloat())) % 1f)) * (thumbTravel * 0.8f)
                }
                trailPaint.color = Color.parseColor("#38BDF8")
                canvas.drawCircle(curX, thumbY, 4.2f * density, trailPaint)

                val arrowShift = sin(clockPhase * 2f) * 3f * density
                scrollIconPath.reset()
                if (animMode == CursorAnimMode.SCROLL_DOWN) {
                    val ay = curY + hHalf + 8f * density + arrowShift
                    scrollIconPath.moveTo(curX - 5f * density, ay - 3f * density)
                    scrollIconPath.lineTo(curX, ay + 2.5f * density)
                    scrollIconPath.lineTo(curX + 5f * density, ay - 3f * density)
                } else if (animMode == CursorAnimMode.SCROLL_UP) {
                    val ay = curY - hHalf - 8f * density + arrowShift
                    scrollIconPath.moveTo(curX - 5f * density, ay + 3f * density)
                    scrollIconPath.lineTo(curX, ay - 2.5f * density)
                    scrollIconPath.lineTo(curX + 5f * density, ay + 3f * density)
                } else {
                    val dir = if (cos(swipeAngleRad) >= 0f) 1f else -1f
                    val ax = curX + dir * (wHalf + 8f * density) + arrowShift
                    scrollIconPath.moveTo(ax - dir * 3f * density, curY - 5f * density)
                    scrollIconPath.lineTo(ax + dir * 2.5f * density, curY)
                    scrollIconPath.lineTo(ax - dir * 3f * density, curY + 5f * density)
                }
                shapeStrokePaint.color = Color.parseColor("#F4F4F5")
                shapeStrokePaint.strokeWidth = 2.1f * density
                canvas.drawPath(scrollIconPath, shapeStrokePaint)
            } else {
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
            }

            if (width > 0 && height > 0) {
                if (isCompleted && summaryLine1.isNotBlank()) {
                    val line1W = summaryPaint.measureText(summaryLine1)
                    val line2W = if (summaryLine2.isNotBlank()) summaryPaint.measureText(summaryLine2) else 0f
                    val contentW = max(line1W, line2W)
                    val padH = 14f * density
                    val boxW = (contentW + padH * 2f).coerceIn(140f * density, width - 28f * density)
                    val lineH = 16f * density
                    val boxH = if (summaryLine2.isNotBlank()) lineH * 2f + 16f * density else lineH + 16f * density
                    val bx = ((width - boxW) / 2f).coerceIn(14f * density, max(14f * density, width - boxW - 14f * density))
                    val by = (height - boxH - 96f * density).coerceIn(48f * density, max(48f * density, height - boxH - 48f * density))

                    pillRect.set(bx, by, bx + boxW, by + boxH)
                    pillBorderPaint.color = Color.parseColor("#8834D399")
                    canvas.drawRoundRect(pillRect, 14f * density, 14f * density, pillBgPaint)
                    canvas.drawRoundRect(pillRect, 14f * density, 14f * density, pillBorderPaint)

                    val fm = summaryPaint.fontMetrics
                    val textOffset = (fm.ascent + fm.descent) / 2f
                    val y1 = by + 8f * density + lineH / 2f - textOffset
                    canvas.drawText(summaryLine1, bx + padH, y1, summaryPaint)
                    if (summaryLine2.isNotBlank()) {
                        val y2 = by + 8f * density + lineH * 1.5f - textOffset
                        canvas.drawText(summaryLine2, bx + padH, y2, summaryPaint)
                    }
                } else if (statusText.isNotBlank()) {
                    val display = if (statusText.length > 30) statusText.take(29) + "…" else statusText
                    val textW = textPaint.measureText(display)
                    val padH = 10f * density
                    val pillW = textW + padH * 2f + 12f * density
                    val pillH = 25f * density
                    val minX = 10f * density
                    val maxX = max(minX, width - pillW - 10f * density)
                    val minY = 36f * density
                    val maxY = max(minY, height - pillH - 24f * density)
                    val px = (curX - pillW / 2f).coerceIn(minX, maxX)
                    val py = (curY + (if (longPressActive) 32f else 24f) * density).coerceIn(minY, maxY)
                    pillRect.set(px, py, px + pillW, py + pillH)

                    val borderCol = when (animMode) {
                        CursorAnimMode.WARNING -> Color.parseColor("#CCF59E0B")
                        CursorAnimMode.THINKING -> Color.parseColor("#998AB4F8")
                        CursorAnimMode.SCANNING,
                        CursorAnimMode.LONG_PRESS,
                        CursorAnimMode.SCROLL_DOWN,
                        CursorAnimMode.SCROLL_UP,
                        CursorAnimMode.SWIPE_HORIZ -> Color.parseColor("#9938BDF8")
                        else -> Color.parseColor("#443F3F46")
                    }
                    pillBorderPaint.color = borderCol
                    canvas.drawRoundRect(pillRect, pillH / 2f, pillH / 2f, pillBgPaint)
                    canvas.drawRoundRect(pillRect, pillH / 2f, pillH / 2f, pillBorderPaint)

                    val dotColor = when (animMode) {
                        CursorAnimMode.WARNING -> Color.parseColor("#F59E0B")
                        CursorAnimMode.THINKING -> Color.parseColor("#A855F7")
                        CursorAnimMode.SCANNING,
                        CursorAnimMode.LONG_PRESS,
                        CursorAnimMode.SCROLL_DOWN,
                        CursorAnimMode.SCROLL_UP,
                        CursorAnimMode.SWIPE_HORIZ -> Color.parseColor("#38BDF8")
                        else -> Color.parseColor("#34D399")
                    }
                    trailPaint.color = dotColor
                    canvas.drawCircle(px + padH + 3f * density, py + pillH / 2f, 3.2f * density, trailPaint)

                    val fm = textPaint.fontMetrics
                    val textY = py + pillH / 2f - (fm.ascent + fm.descent) / 2f
                    canvas.drawText(display, px + padH + 10f * density, textY, textPaint)
                }
            }
        }
    }
}
