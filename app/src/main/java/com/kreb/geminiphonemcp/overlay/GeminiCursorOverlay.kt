package com.kreb.geminiphonemcp.overlay

import android.animation.ValueAnimator
import android.content.Context
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.LinearGradient
import android.graphics.Paint
import android.graphics.Path
import android.graphics.PixelFormat
import android.graphics.RadialGradient
import android.graphics.RectF
import android.graphics.Shader
import android.graphics.Typeface
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.provider.Settings
import android.util.DisplayMetrics
import android.view.Gravity
import android.view.MotionEvent
import android.view.View
import android.view.WindowManager
import android.view.animation.DecelerateInterpolator
import android.view.animation.LinearInterpolator
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.ProgressBar
import android.widget.TextView
import androidx.core.content.ContextCompat
import com.kreb.geminiphonemcp.R
import kotlinx.coroutines.CompletableDeferred
import kotlin.math.hypot
import kotlin.math.max
import kotlin.math.min
import kotlin.math.sin

enum class ApprovalDecision {
    ALLOW_ONCE,
    ALLOW_5_MIN,
    DENY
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

    fun setStatus(label: String, warning: Boolean = false) {
        mainHandler.post {
            if (cursorView == null) show()
            cursorView?.setStatus(label, warning)
        }
    }

    fun playTapPulse(x: Float, y: Float, label: String = "") {
        mainHandler.post {
            if (cursorView == null) show()
            cursorView?.playTap(x, y, label)
        }
    }

    fun playSwipe(x1: Float, y1: Float, x2: Float, y2: Float, durationMs: Long, label: String = "") {
        mainHandler.post {
            if (cursorView == null) show()
            cursorView?.playSwipe(x1, y1, x2, y2, durationMs, label)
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
            if (!canDrawOverlays()) {
                deferred.complete(ApprovalDecision.DENY)
                return@post
            }
            refreshScreenMetrics()
            if (cursorView == null) show()
            cursorView?.animateMoveTo(targetX, targetY, "Onay bekleniyor...", true, null)
            dismissApproval(ApprovalDecision.DENY)
            currentDeferred = deferred

            val cardWidth = min((screenWidth * 0.86f).toInt(), dp(312))
            val container = LinearLayout(context).apply {
                orientation = LinearLayout.VERTICAL
                background = ContextCompat.getDrawable(
                    context,
                    if (isBankingOrProtected) R.drawable.bg_approval_card_warn else R.drawable.bg_approval_card
                )
                setPadding(dp(14), dp(12), dp(14), dp(12))
                elevation = dp(12).toFloat()
            }

            val header = LinearLayout(context).apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = Gravity.CENTER_VERTICAL
            }
            val iconView = ImageView(context).apply {
                setImageResource(if (isBankingOrProtected) R.drawable.ic_warning else R.drawable.ic_shield_lock)
                if (!isBankingOrProtected) {
                    setColorFilter(Color.parseColor("#60A5FA"))
                }
                layoutParams = LinearLayout.LayoutParams(dp(20), dp(20)).apply {
                    marginEnd = dp(8)
                }
            }
            val titleView = TextView(context).apply {
                text = title
                setTextColor(if (isBankingOrProtected) Color.parseColor("#FCD34D") else Color.parseColor("#E0E7FF"))
                textSize = 13.5f
                setTypeface(Typeface.DEFAULT_BOLD)
            }
            header.addView(iconView)
            header.addView(titleView)
            container.addView(header)

            val msgView = TextView(context).apply {
                text = message
                setTextColor(Color.parseColor("#CBD5E1"))
                textSize = 12.5f
                setPadding(0, dp(6), 0, dp(8))
            }
            container.addView(msgView)

            val progressBar = ProgressBar(context, null, android.R.attr.progressBarStyleHorizontal).apply {
                max = 1000
                progress = 1000
                layoutParams = LinearLayout.LayoutParams(
                    LinearLayout.LayoutParams.MATCH_PARENT,
                    dp(4)
                ).apply { bottomMargin = dp(10) }
                progressDrawable?.setTint(
                    if (isBankingOrProtected) Color.parseColor("#F59E0B") else Color.parseColor("#4F8CFF")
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
        cursorView?.setWarningMode(false)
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
            layoutParams = LinearLayout.LayoutParams(dp(14), dp(14)).apply { marginEnd = dp(6) }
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
            y = (screenHeight * 0.28f).toInt()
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
                    if (kotlin.math.abs(dy) > dp(6)) moved = true
                    params.y = (initialY + dy).coerceIn(dp(48), max(dp(48), screenHeight - dp(120)))
                    try { wm.updateViewLayout(pill, params) } catch (_: Exception) {}
                    true
                }
                MotionEvent.ACTION_UP -> {
                    if (!moved) {
                        onKillSwitch()
                    }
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

    private inner class SparkleCursorView(context: Context) : View(context) {
        private var curX = screenWidth * 0.5f
        private var curY = screenHeight * 0.45f
        private var statusText = "Gemini Hazır"
        private var isWarning = false
        private var starScale = 1f
        private var rippleRadius = 0f
        private var rippleAlpha = 0
        private var breathPhase = 0f

        private val trail = ArrayDeque<Pair<Float, Float>>()
        private val maxTrail = 16

        private var moveAnimator: ValueAnimator? = null
        private var rippleAnimator: ValueAnimator? = null
        private val breathAnimator = ValueAnimator.ofFloat(0f, (Math.PI * 2).toFloat()).apply {
            duration = 2200L
            repeatCount = ValueAnimator.INFINITE
            interpolator = LinearInterpolator()
            addUpdateListener {
                breathPhase = it.animatedValue as Float
                invalidate()
            }
            start()
        }

        private val starPath = Path()
        private val starPaint = Paint(Paint.ANTI_ALIAS_FLAG)
        private val glowPaint = Paint(Paint.ANTI_ALIAS_FLAG)
        private val borderPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            style = Paint.Style.STROKE
            strokeWidth = 1.6f * density
            color = Color.argb(210, 255, 255, 255)
        }
        private val trailPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            style = Paint.Style.FILL
        }
        private val ripplePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            style = Paint.Style.STROKE
            strokeWidth = 2.6f * density
        }
        private val pillBgPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = Color.argb(220, 15, 23, 42)
        }
        private val pillBorderPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            style = Paint.Style.STROKE
            strokeWidth = 1.1f * density
        }
        private val textPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = Color.parseColor("#F1F5F9")
            textSize = 11.5f * density
            typeface = Typeface.create(Typeface.SANS_SERIF, Typeface.BOLD)
        }
        private val pillRect = RectF()

        fun setStatus(label: String, warning: Boolean) {
            statusText = label
            isWarning = warning
            invalidate()
        }

        fun setWarningMode(warning: Boolean) {
            isWarning = warning
            invalidate()
        }

        fun animateMoveTo(targetX: Float, targetY: Float, label: String, warning: Boolean, onEnd: (() -> Unit)?) {
            if (label.isNotBlank()) statusText = label
            isWarning = warning
            val startX = curX
            val startY = curY
            val dist = hypot(targetX - startX, targetY - startY)
            val ctrlX = (startX + targetX) / 2f + (targetY - startY) * 0.12f
            val ctrlY = (startY + targetY) / 2f - (targetX - startX) * 0.12f

            moveAnimator?.cancel()
            moveAnimator = ValueAnimator.ofFloat(0f, 1f).apply {
                duration = (220L + (dist * 0.28f).toLong()).coerceIn(220L, 620L)
                interpolator = DecelerateInterpolator(1.7f)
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
            animateMoveTo(x, y, label.ifBlank { "Dokunuluyor..." }, false) {
                rippleAnimator?.cancel()
                rippleAnimator = ValueAnimator.ofFloat(0f, 1f).apply {
                    duration = 460L
                    interpolator = DecelerateInterpolator()
                    addUpdateListener { anim ->
                        val f = anim.animatedValue as Float
                        rippleRadius = f * 34f * density
                        rippleAlpha = ((1f - f) * 230).toInt()
                        starScale = if (f < 0.35f) 1f - 0.25f * (f / 0.35f) else 0.75f + 0.25f * ((f - 0.35f) / 0.65f)
                        invalidate()
                    }
                    start()
                }
            }
        }

        fun playSwipe(x1: Float, y1: Float, x2: Float, y2: Float, durationMs: Long, label: String) {
            curX = x1
            curY = y1
            statusText = label.ifBlank { "Kaydırılıyor..." }
            isWarning = false
            moveAnimator?.cancel()
            moveAnimator = ValueAnimator.ofFloat(0f, 1f).apply {
                duration = durationMs.coerceIn(180L, 1800L)
                interpolator = DecelerateInterpolator()
                addUpdateListener { anim ->
                    val t = anim.animatedValue as Float
                    curX = x1 + (x2 - x1) * t
                    curY = y1 + (y2 - y1) * t
                    if (trail.size >= maxTrail) trail.removeFirst()
                    trail.addLast(curX to curY)
                    invalidate()
                }
                addListener(object : android.animation.AnimatorListenerAdapter() {
                    override fun onAnimationEnd(animation: android.animation.Animator) {
                        trail.clear()
                        invalidate()
                    }
                })
                start()
            }
        }

        override fun onDetachedFromWindow() {
            super.onDetachedFromWindow()
            breathAnimator.cancel()
            moveAnimator?.cancel()
            rippleAnimator?.cancel()
        }

        override fun onDraw(canvas: Canvas) {
            super.onDraw(canvas)

            val n = trail.size
            trail.forEachIndexed { idx, (tx, ty) ->
                val ratio = (idx + 1).toFloat() / max(1, n)
                trailPaint.color = if (isWarning) {
                    Color.argb((ratio * 110).toInt(), 245, 158, 11)
                } else {
                    Color.argb((ratio * 120).toInt(), 129, 140, 248)
                }
                canvas.drawCircle(tx, ty, (2.2f + ratio * 5.2f) * density, trailPaint)
            }

            if (rippleAlpha > 0) {
                ripplePaint.color = if (isWarning) {
                    Color.argb(rippleAlpha, 245, 158, 11)
                } else {
                    Color.argb(rippleAlpha, 56, 189, 248)
                }
                canvas.drawCircle(curX, curY, rippleRadius, ripplePaint)
            }

            val breath = 1f + 0.07f * sin(breathPhase)
            val haloRadius = 26f * density * breath
            glowPaint.shader = RadialGradient(
                curX, curY, haloRadius,
                intArrayOf(
                    if (isWarning) Color.argb(145, 245, 158, 11) else Color.argb(145, 139, 92, 246),
                    if (isWarning) Color.argb(55, 239, 68, 68) else Color.argb(60, 56, 189, 248),
                    Color.TRANSPARENT
                ),
                floatArrayOf(0f, 0.55f, 1f),
                Shader.TileMode.CLAMP
            )
            canvas.drawCircle(curX, curY, haloRadius, glowPaint)

            val r = 15.5f * density * starScale * breath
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
                if (isWarning) {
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
                val display = if (statusText.length > 28) statusText.take(27) + "..." else statusText
                val textW = textPaint.measureText(display)
                val padH = 10f * density
                val pillW = textW + padH * 2f + 12f * density
                val pillH = 24f * density
                val minX = 10f * density
                val maxX = max(minX, width - pillW - 10f * density)
                val minY = 36f * density
                val maxY = max(minY, height - pillH - 24f * density)
                val px = (curX - pillW / 2f).coerceIn(minX, maxX)
                val py = (curY + r + 8f * density).coerceIn(minY, maxY)
                pillRect.set(px, py, px + pillW, py + pillH)
                pillBorderPaint.color = if (isWarning) Color.parseColor("#B4F59E0B") else Color.parseColor("#994F8CFF")
                canvas.drawRoundRect(pillRect, pillH / 2f, pillH / 2f, pillBgPaint)
                canvas.drawRoundRect(pillRect, pillH / 2f, pillH / 2f, pillBorderPaint)

                trailPaint.color = if (isWarning) Color.parseColor("#F59E0B") else Color.parseColor("#38BDF8")
                canvas.drawCircle(px + padH + 3f * density, py + pillH / 2f, 3.2f * density, trailPaint)

                val fm = textPaint.fontMetrics
                val textY = py + pillH / 2f - (fm.ascent + fm.descent) / 2f
                canvas.drawText(display, px + padH + 10f * density, textY, textPaint)
            }
        }
    }
}
