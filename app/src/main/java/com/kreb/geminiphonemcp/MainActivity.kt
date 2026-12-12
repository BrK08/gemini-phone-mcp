package com.kreb.geminiphonemcp

import android.Manifest
import android.accessibilityservice.AccessibilityServiceInfo
import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.content.res.ColorStateList
import android.graphics.Color
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.graphics.drawable.RippleDrawable
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.os.PowerManager
import android.provider.Settings
import android.view.Gravity
import android.view.View
import android.view.accessibility.AccessibilityManager
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import android.widget.Toast
import androidx.appcompat.app.AlertDialog
import androidx.appcompat.app.AppCompatActivity
import androidx.appcompat.widget.SwitchCompat
import androidx.core.app.ActivityCompat
import androidx.core.content.ContextCompat
import com.kreb.geminiphonemcp.net.RelaySocketClient
import com.kreb.geminiphonemcp.security.AppLanguage
import com.kreb.geminiphonemcp.security.PermissionMode
import com.kreb.geminiphonemcp.security.SecurityConfig
import com.kreb.geminiphonemcp.service.GeminiAccessibilityService
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch

class MainActivity : AppCompatActivity() {

    private val uiScope = CoroutineScope(SupervisorJob() + Dispatchers.Main)
    private lateinit var config: SecurityConfig
    private lateinit var httpHelper: RelaySocketClient

    private var lastPairingCode: String? = null
    private var lastPairingWasError = false

    private lateinit var statusDot: View
    private lateinit var statusText: TextView
    private lateinit var pairingCodeText: TextView
    private lateinit var pairingSubText: TextView
    private lateinit var primaryConnectBtn: TextView
    private lateinit var modeDescText: TextView
    private lateinit var protectedCountBadge: TextView

    private lateinit var accessibilityStatusBadge: TextView
    private lateinit var overlayStatusBadge: TextView
    private lateinit var batteryStatusBadge: TextView

    private val modeSegments = mutableMapOf<PermissionMode, TextView>()
    private val langSegments = mutableMapOf<AppLanguage, TextView>()

    private fun tr(trText: String, enText: String): String =
        if (config.appLanguage == AppLanguage.EN) enText else trText

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        config = SecurityConfig(this)
        httpHelper = RelaySocketClient(config, {}, { _, _, _ -> })

        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            if (ContextCompat.checkSelfPermission(this, Manifest.permission.POST_NOTIFICATIONS)
                != PackageManager.PERMISSION_GRANTED
            ) {
                ActivityCompat.requestPermissions(this, arrayOf(Manifest.permission.POST_NOTIFICATIONS), 101)
            }
        }

        rebuildUi()

        GeminiAccessibilityService.onStatusListener = { state ->
            runOnUiThread { updateConnectionStateUi(state) }
        }
    }

    override fun onResume() {
        super.onResume()
        refreshPermissionsUi()
        refreshProtectedCount()
        updateConnectionStateUi(GeminiAccessibilityService.connectionState)
    }

    override fun onDestroy() {
        super.onDestroy()
        GeminiAccessibilityService.onStatusListener = null
        uiScope.cancel()
    }

    private fun rebuildUi() {
        modeSegments.clear()
        langSegments.clear()
        setContentView(buildMinimalistUi())
        refreshPairingDisplay()
        refreshPermissionsUi()
        refreshProtectedCount()
        updateConnectionStateUi(GeminiAccessibilityService.connectionState)
    }

    private fun refreshPairingDisplay() {
        val code = lastPairingCode
        if (!code.isNullOrBlank()) {
            pairingCodeText.text = code
            pairingSubText.text = if (lastPairingWasError) {
                tr("Bağlantı hatası · Tekrar deneyin", "Connection error · Tap to retry")
            } else {
                tr("Panoya kopyalandı · Gemini '+ Custom' ekranına girin", "Copied · Enter code in Gemini '+ Custom'")
            }
        } else {
            pairingCodeText.text = "---- ----"
            pairingSubText.text = tr("Yeni eşleştirme kodu için dokunun · 10 dk geçerli", "Tap for pairing code · Valid 10m")
        }
    }

    private fun buildMinimalistUi(): View {
        val scroll = ScrollView(this).apply {
            setBackgroundColor(Color.parseColor("#0B0B0D"))
            isVerticalScrollBarEnabled = false
        }

        val root = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(20), dp(24), dp(20), dp(40))
        }
        scroll.addView(root)

        val topBar = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT
            ).apply { bottomMargin = dp(24) }
        }

        topBar.addView(ImageView(this).apply {
            setImageResource(R.drawable.ic_gemini_sparkle)
            layoutParams = LinearLayout.LayoutParams(dp(30), dp(30)).apply { marginEnd = dp(12) }
        })

        val brandCol = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f)
            addView(TextView(context).apply {
                text = "Gemini Phone MCP"
                setTextColor(Color.parseColor("#F4F4F5"))
                textSize = 19f
                typeface = Typeface.create("sans-serif-medium", Typeface.BOLD)
                letterSpacing = -0.02f
            })
            addView(TextView(context).apply {
                text = "${config.deviceName} · v1.6.0"
                setTextColor(Color.parseColor("#71717A"))
                textSize = 12f
            })
        }
        topBar.addView(brandCol)

        val statusPill = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            background = ContextCompat.getDrawable(context, R.drawable.bg_status_pill)
            setPadding(dp(11), dp(6), dp(12), dp(6))
        }
        statusDot = View(this).apply {
            layoutParams = LinearLayout.LayoutParams(dp(7), dp(7)).apply { marginEnd = dp(6) }
            background = GradientDrawable().apply {
                shape = GradientDrawable.OVAL
                setColor(Color.parseColor("#52525B"))
            }
        }
        statusText = TextView(this).apply {
            text = tr("Kapalı", "Off")
            setTextColor(Color.parseColor("#D4D4D8"))
            textSize = 11.5f
            typeface = Typeface.create("sans-serif-medium", Typeface.NORMAL)
        }
        statusPill.addView(statusDot)
        statusPill.addView(statusText)
        topBar.addView(statusPill)
        root.addView(topBar)

        val heroSurface = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            background = ContextCompat.getDrawable(context, R.drawable.bg_surface_group)
            setPadding(dp(16), dp(16), dp(16), dp(16))
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT
            ).apply { bottomMargin = dp(22) }
        }

        val codeBox = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            gravity = Gravity.CENTER
            background = rippleBackground(R.drawable.bg_code_surface)
            setPadding(dp(16), dp(16), dp(16), dp(14))
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT
            ).apply { bottomMargin = dp(12) }
            setOnClickListener {
                val cur = lastPairingCode
                if (cur.isNullOrBlank() || lastPairingWasError) {
                    generatePairingCode()
                } else {
                    copyText(cur, tr("Eşleştirme kodu kopyalandı", "Pairing code copied"))
                }
            }
        }
        pairingCodeText = TextView(this).apply {
            text = "---- ----"
            setTextColor(Color.parseColor("#F4F4F5"))
            textSize = 27f
            letterSpacing = 0.18f
            typeface = Typeface.MONOSPACE
            gravity = Gravity.CENTER
        }
        pairingSubText = TextView(this).apply {
            setTextColor(Color.parseColor("#71717A"))
            textSize = 11.5f
            gravity = Gravity.CENTER
            setPadding(0, dp(5), 0, 0)
        }
        codeBox.addView(pairingCodeText)
        codeBox.addView(pairingSubText)
        heroSurface.addView(codeBox)

        val heroActions = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }

        primaryConnectBtn = TextView(this).apply {
            text = tr("Bağlan", "Connect")
            setTextColor(Color.parseColor("#09090B"))
            textSize = 13.5f
            typeface = Typeface.create("sans-serif-medium", Typeface.BOLD)
            gravity = Gravity.CENTER
            background = rippleBackground(R.drawable.bg_btn_mono_primary)
            setPadding(dp(14), dp(12), dp(14), dp(12))
            layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1.15f).apply {
                marginEnd = dp(8)
            }
            setOnClickListener {
                val svc = GeminiAccessibilityService.instance
                if (svc == null) {
                    toast(tr("Önce Erişilebilirlik iznini açın.", "Enable Accessibility service first."))
                    openAccessibilitySettings()
                } else if (GeminiAccessibilityService.connectionState == "connected" ||
                    GeminiAccessibilityService.connectionState == "connecting"
                ) {
                    svc.stopRelay()
                } else {
                    svc.startRelay()
                }
            }
        }
        heroActions.addView(primaryConnectBtn)

        heroActions.addView(makeTonalButton(tr("Yeni Kod", "New Code"), 1f) {
            generatePairingCode()
        }.apply {
            (layoutParams as LinearLayout.LayoutParams).marginEnd = dp(8)
        })

        heroActions.addView(makeTonalButton("URL", 0.65f) {
            copyText("${config.relayUrl}/mcp", tr("MCP URL panoya kopyalandı", "MCP URL copied"))
        })

        heroSurface.addView(heroActions)
        root.addView(heroSurface)

        root.addView(makeSectionLabel(tr("İZİN MODU", "PERMISSION MODE")))

        val segWrap = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            background = ContextCompat.getDrawable(context, R.drawable.bg_surface_group)
            setPadding(dp(12), dp(12), dp(12), dp(14))
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT
            ).apply { bottomMargin = dp(22) }
        }

        val segTrack = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            background = ContextCompat.getDrawable(context, R.drawable.bg_seg_track)
            setPadding(dp(4), dp(4), dp(4), dp(4))
        }

        for (mode in PermissionMode.entries) {
            val seg = TextView(this).apply {
                text = mode.shortLabel(config.appLanguage)
                textSize = 13f
                typeface = Typeface.create("sans-serif-medium", Typeface.BOLD)
                gravity = Gravity.CENTER
                setPadding(dp(8), dp(10), dp(8), dp(10))
                layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f)
                setOnClickListener {
                    config.permissionMode = mode
                    refreshModeSegments()
                    GeminiAccessibilityService.instance?.applyLanguageSetting()
                }
            }
            modeSegments[mode] = seg
            segTrack.addView(seg)
        }
        segWrap.addView(segTrack)

        modeDescText = TextView(this).apply {
            setTextColor(Color.parseColor("#A1A1AA"))
            textSize = 12f
            setPadding(dp(4), dp(10), dp(4), 0)
        }
        segWrap.addView(modeDescText)
        refreshModeSegments()
        root.addView(segWrap)

        root.addView(makeSectionLabel(tr("KONTROL & DENEYİM", "CONTROL & EXPERIENCE")))

        val expGroup = makeGroupedSurface()
        expGroup.addView(makeSwitchRow(
            tr("Hızlı Gemini Barı", "Quick Gemini Bar"),
            tr("Ekran kenarında ince tutamaç · Otomatik @Gemini Phone Mcp ekler", "Edge handle · Auto-prepends @Gemini Phone Mcp"),
            config.chatBubbleEnabled
        ) { checked ->
            config.chatBubbleEnabled = checked
            GeminiAccessibilityService.instance?.refreshChatBubbleState()
            toast(
                if (checked) tr("Hızlı Gemini tutamacı açıldı", "Quick Gemini handle enabled")
                else tr("Hızlı Gemini tutamacı kapatıldı", "Quick Gemini handle disabled")
            )
        })
        expGroup.addView(makeDivider())
        expGroup.addView(makeSwitchRow(
            tr("Simgeye Tıklayarak Aç", "Tap Icon to Open"),
            tr("Uygulamaları ana ekranda bulup imleçle dokunarak açar", "Finds and taps app icons on the home screen"),
            config.visualAppTapEnabled
        ) { checked ->
            config.visualAppTapEnabled = checked
        })
        expGroup.addView(makeDivider())
        expGroup.addView(makeActionRow(
            tr("Hızlı Barı Şimdi Aç", "Open Quick Bar Now"),
            tr("Ekranın altında Gemini'a sorun çubuğunu göster", "Show the Gemini prompt bar at the bottom"),
            null
        ) {
            val svc = GeminiAccessibilityService.instance
            if (svc == null) {
                toast(tr("Önce Erişilebilirlik iznini açın.", "Enable Accessibility service first."))
                openAccessibilitySettings()
            } else if (!Settings.canDrawOverlays(this)) {
                toast(tr("Üstte gösterme iznini açın.", "Enable display over other apps first."))
                openOverlaySettings()
            } else {
                config.chatBubbleEnabled = true
                svc.openQuickGeminiBar()
            }
        })
        expGroup.addView(makeDivider())
        expGroup.addView(makeActionRow(
            tr("İmleç Animasyonlarını Test Et", "Test Cursor Animations"),
            tr("Tarama, dokunma, kaydırma, basılı tutma ve tik özeti demosu", "Demo scan, tap, scroll, long-press, and summary check"),
            null
        ) {
            val svc = GeminiAccessibilityService.instance
            if (svc == null) {
                toast(tr("Önce Erişilebilirlik iznini açın.", "Enable Accessibility service first."))
                openAccessibilitySettings()
            } else if (!Settings.canDrawOverlays(this)) {
                toast(tr("Üstte gösterme iznini açın.", "Enable display over other apps first."))
                openOverlaySettings()
            } else {
                svc.runVisualDemo()
            }
        })
        root.addView(expGroup)

        root.addView(makeSectionLabel(tr("GÜVENLİK & DİL", "SECURITY & LANGUAGE")))

        val secGroup = makeGroupedSurface()
        secGroup.addView(makeSwitchRow(
            tr("Gizlilik Kalkanı", "Privacy Shield"),
            tr("Şifre, kart no, IBAN, TCKN ve OTP kodlarını cihazda maskeler", "Masks passwords, cards, IBAN, TCKN, and OTP on-device"),
            config.privacyShieldEnabled
        ) { checked ->
            config.privacyShieldEnabled = checked
        })
        secGroup.addView(makeDivider())

        val langRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(dp(16), dp(13), dp(14), dp(13))
        }
        val langLabels = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f).apply {
                marginEnd = dp(10)
            }
            addView(TextView(context).apply {
                text = tr("Uygulama Dili", "App Language")
                setTextColor(Color.parseColor("#F4F4F5"))
                textSize = 14f
                typeface = Typeface.create("sans-serif-medium", Typeface.NORMAL)
            })
            addView(TextView(context).apply {
                text = tr("Türkçe / English arayüz ve imleç metinleri", "Turkish / English UI & cursor labels")
                setTextColor(Color.parseColor("#71717A"))
                textSize = 12f
                setPadding(0, dp(2), 0, 0)
            })
        }
        val langTrack = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            background = ContextCompat.getDrawable(context, R.drawable.bg_seg_track)
            setPadding(dp(3), dp(3), dp(3), dp(3))
        }
        for (lang in AppLanguage.entries) {
            val btn = TextView(this).apply {
                text = if (lang == AppLanguage.TR) "TR" else "EN"
                textSize = 12f
                typeface = Typeface.create("sans-serif-medium", Typeface.BOLD)
                gravity = Gravity.CENTER
                setPadding(dp(12), dp(6), dp(12), dp(6))
                setOnClickListener {
                    if (config.appLanguage != lang) {
                        config.appLanguage = lang
                        GeminiAccessibilityService.instance?.applyLanguageSetting()
                        rebuildUi()
                    }
                }
            }
            langSegments[lang] = btn
            langTrack.addView(btn)
        }
        refreshLangSegments()
        langRow.addView(langLabels)
        langRow.addView(langTrack)
        secGroup.addView(langRow)

        secGroup.addView(makeDivider())
        protectedCountBadge = TextView(this).apply {
            setTextColor(Color.parseColor("#71717A"))
            textSize = 12f
        }
        secGroup.addView(makeActionRow(
            tr("Korumalı Uygulamalar", "Protected Apps"),
            tr("Bankacılık ve finans uygulamalarında imleç üstü onay", "Require on-cursor approval for banking & finance apps"),
            protectedCountBadge
        ) {
            showProtectedAppsDialog()
        })
        secGroup.addView(makeDivider())
        secGroup.addView(makeDestructiveRow(tr("Tüm Oturumları Sıfırla", "Reset All Sessions")) {
            revokeAllSessions()
        })
        root.addView(secGroup)

        root.addView(makeSectionLabel(tr("CİHAZ İZİNLERİ", "DEVICE PERMISSIONS")))

        val permGroup = makeGroupedSurface()
        accessibilityStatusBadge = makeStatusBadge()
        overlayStatusBadge = makeStatusBadge()
        batteryStatusBadge = makeStatusBadge()

        permGroup.addView(makeActionRow(
            tr("Erişilebilirlik Servisi", "Accessibility Service"),
            tr("Ekran okuma ve imleç tıklamaları için gerekli", "Required for screen reading and cursor gestures"),
            accessibilityStatusBadge
        ) { openAccessibilitySettings() })
        permGroup.addView(makeDivider())
        permGroup.addView(makeActionRow(
            tr("Üstte Gösterme", "Display Over Other Apps"),
            tr("İmleç, hızlı bar ve onay kartı için gerekli", "Required for cursor, quick bar, and approval card"),
            overlayStatusBadge
        ) { openOverlaySettings() })
        permGroup.addView(makeDivider())
        permGroup.addView(makeActionRow(
            tr("Pil Kısıtlaması", "Battery Optimization"),
            tr("Arka planda bağlantının kopmaması için önerilir", "Recommended to keep background connection alive"),
            batteryStatusBadge
        ) { requestBatteryIgnore() })
        root.addView(permGroup)

        root.addView(TextView(this).apply {
            text = tr(
                "Android 13+ / Xiaomi cihazlarda Erişilebilirlik anahtarı kapalı görünürse: Uygulama Bilgileri → Sağ üst 3 nokta → Kısıtlı ayarlara izin ver.",
                "On Android 13+ / Xiaomi, if Accessibility toggle is restricted: App Info → Top-right 3 dots → Allow restricted settings."
            )
            setTextColor(Color.parseColor("#52525B"))
            textSize = 11.5f
            setPadding(dp(4), 0, dp(4), dp(8))
        })

        return scroll
    }

    private fun makeSectionLabel(text: String): TextView = TextView(this).apply {
        this.text = text
        setTextColor(Color.parseColor("#71717A"))
        textSize = 11f
        letterSpacing = 0.09f
        typeface = Typeface.create("sans-serif-medium", Typeface.BOLD)
        setPadding(dp(4), 0, dp(4), dp(8))
    }

    private fun makeGroupedSurface(): LinearLayout = LinearLayout(this).apply {
        orientation = LinearLayout.VERTICAL
        background = ContextCompat.getDrawable(context, R.drawable.bg_surface_group)
        layoutParams = LinearLayout.LayoutParams(
            LinearLayout.LayoutParams.MATCH_PARENT,
            LinearLayout.LayoutParams.WRAP_CONTENT
        ).apply { bottomMargin = dp(22) }
    }

    private fun makeDivider(): View = View(this).apply {
        setBackgroundColor(Color.parseColor("#202026"))
        layoutParams = LinearLayout.LayoutParams(
            LinearLayout.LayoutParams.MATCH_PARENT,
            1
        ).apply {
            marginStart = dp(16)
            marginEnd = dp(16)
        }
    }

    private fun makeTonalButton(label: String, weight: Float, onClick: () -> Unit): TextView {
        return TextView(this).apply {
            text = label
            setTextColor(Color.parseColor("#E4E4E7"))
            textSize = 13f
            typeface = Typeface.create("sans-serif-medium", Typeface.NORMAL)
            gravity = Gravity.CENTER
            background = rippleBackground(R.drawable.bg_btn_tonal)
            setPadding(dp(12), dp(12), dp(12), dp(12))
            layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, weight)
            setOnClickListener { onClick() }
        }
    }

    private fun makeSwitchRow(
        title: String,
        subtitle: String,
        initial: Boolean,
        onToggle: (Boolean) -> Unit
    ): LinearLayout {
        val row = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(dp(16), dp(14), dp(14), dp(14))
        }
        val textCol = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f).apply {
                marginEnd = dp(12)
            }
            addView(TextView(context).apply {
                text = title
                setTextColor(Color.parseColor("#F4F4F5"))
                textSize = 14f
                typeface = Typeface.create("sans-serif-medium", Typeface.NORMAL)
            })
            addView(TextView(context).apply {
                text = subtitle
                setTextColor(Color.parseColor("#71717A"))
                textSize = 12f
                setPadding(0, dp(2), 0, 0)
            })
        }
        val sw = SwitchCompat(this).apply {
            isChecked = initial
            thumbTintList = ColorStateList(
                arrayOf(intArrayOf(android.R.attr.state_checked), intArrayOf()),
                intArrayOf(Color.parseColor("#09090B"), Color.parseColor("#A1A1AA"))
            )
            trackTintList = ColorStateList(
                arrayOf(intArrayOf(android.R.attr.state_checked), intArrayOf()),
                intArrayOf(Color.parseColor("#F4F4F5"), Color.parseColor("#27272E"))
            )
            setOnCheckedChangeListener { _, checked -> onToggle(checked) }
        }
        row.addView(textCol)
        row.addView(sw)
        return row
    }

    private fun makeActionRow(
        title: String,
        subtitle: String,
        trailingView: View?,
        onClick: () -> Unit
    ): LinearLayout {
        val row = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(dp(16), dp(14), dp(14), dp(14))
            background = RippleDrawable(ColorStateList.valueOf(Color.parseColor("#22FFFFFF")), null, null)
            setOnClickListener { onClick() }
        }
        val textCol = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f).apply {
                marginEnd = dp(10)
            }
            addView(TextView(context).apply {
                text = title
                setTextColor(Color.parseColor("#F4F4F5"))
                textSize = 14f
                typeface = Typeface.create("sans-serif-medium", Typeface.NORMAL)
            })
            addView(TextView(context).apply {
                text = subtitle
                setTextColor(Color.parseColor("#71717A"))
                textSize = 12f
                setPadding(0, dp(2), 0, 0)
            })
        }
        row.addView(textCol)
        if (trailingView != null) {
            row.addView(trailingView)
        }
        row.addView(ImageView(this).apply {
            setImageResource(R.drawable.ic_chevron_right)
            setColorFilter(Color.parseColor("#52525B"))
            layoutParams = LinearLayout.LayoutParams(dp(18), dp(18)).apply { marginStart = dp(6) }
        })
        return row
    }

    private fun makeDestructiveRow(title: String, onClick: () -> Unit): TextView {
        return TextView(this).apply {
            text = title
            setTextColor(Color.parseColor("#F87171"))
            textSize = 13.5f
            typeface = Typeface.create("sans-serif-medium", Typeface.NORMAL)
            setPadding(dp(16), dp(15), dp(16), dp(15))
            background = RippleDrawable(ColorStateList.valueOf(Color.parseColor("#22F87171")), null, null)
            setOnClickListener { onClick() }
        }
    }

    private fun makeStatusBadge(): TextView = TextView(this).apply {
        textSize = 12f
        typeface = Typeface.create("sans-serif-medium", Typeface.BOLD)
    }

    private fun rippleBackground(drawableRes: Int): RippleDrawable {
        val base = ContextCompat.getDrawable(this, drawableRes)
        return RippleDrawable(ColorStateList.valueOf(Color.parseColor("#33FFFFFF")), base, null)
    }

    private fun refreshModeSegments() {
        val selected = config.permissionMode
        val lang = config.appLanguage
        for ((mode, tv) in modeSegments) {
            tv.text = mode.shortLabel(lang)
            if (mode == selected) {
                tv.background = ContextCompat.getDrawable(this, R.drawable.bg_seg_active)
                tv.setTextColor(Color.parseColor("#09090B"))
            } else {
                tv.background = null
                tv.setTextColor(Color.parseColor("#A1A1AA"))
            }
        }
        modeDescText.text = "${selected.title(lang)}: ${selected.subtitle(lang)}"
    }

    private fun refreshLangSegments() {
        val selected = config.appLanguage
        for ((lang, tv) in langSegments) {
            if (lang == selected) {
                tv.background = ContextCompat.getDrawable(this, R.drawable.bg_seg_active)
                tv.setTextColor(Color.parseColor("#09090B"))
            } else {
                tv.background = null
                tv.setTextColor(Color.parseColor("#A1A1AA"))
            }
        }
    }

    private fun refreshProtectedCount() {
        val count = config.getProtectedPackages().size
        protectedCountBadge.text = tr("$count uygulama", "$count apps")
    }

    private fun generatePairingCode() {
        pairingCodeText.text = "..."
        uiScope.launch {
            val res = httpHelper.createPairingCode()
            if (res.ok) {
                lastPairingCode = res.code
                lastPairingWasError = false
                refreshPairingDisplay()
                copyText(res.code, tr("Eşleştirme kodu panoya kopyalandı", "Pairing code copied"))
                GeminiAccessibilityService.instance?.startRelay()
            } else {
                lastPairingCode = tr("HATA", "ERROR")
                lastPairingWasError = true
                pairingCodeText.text = lastPairingCode
                pairingSubText.text = res.error
            }
        }
    }

    private fun revokeAllSessions() {
        AlertDialog.Builder(this)
            .setTitle(tr("Oturumları Sıfırla", "Reset Sessions"))
            .setMessage(
                tr(
                    "Bağlı tüm Gemini MCP oturumları iptal edilecek ve cihaz anahtarı yenilenecek. Devam edilsin mi?",
                    "All connected Gemini MCP sessions will be revoked and device secret rotated. Continue?"
                )
            )
            .setPositiveButton(tr("Sıfırla", "Reset")) { _, _ ->
                uiScope.launch {
                    httpHelper.revokeAllSessions()
                    config.rotateDeviceSecret()
                    config.clearTempAllows()
                    GeminiAccessibilityService.instance?.stopRelay()
                    lastPairingCode = null
                    lastPairingWasError = false
                    refreshPairingDisplay()
                    toast(tr("Oturumlar sıfırlandı", "Sessions reset"))
                }
            }
            .setNegativeButton(tr("Vazgeç", "Cancel"), null)
            .show()
    }

    private fun showProtectedAppsDialog() {
        val pm = packageManager
        val launchIntent = Intent(Intent.ACTION_MAIN).addCategory(Intent.CATEGORY_LAUNCHER)
        val apps = pm.queryIntentActivities(launchIntent, 0)
            .map { it.activityInfo.packageName to it.loadLabel(pm).toString() }
            .distinctBy { it.first }
            .sortedBy { it.second.lowercase() }

        val protectedSet = config.getProtectedPackages()
        val names = apps.map { "${it.second}\n(${it.first})" }.toTypedArray()
        val checked = apps.map { protectedSet.contains(it.first) }.toBooleanArray()

        AlertDialog.Builder(this)
            .setTitle(tr("Korumalı Uygulamalar", "Protected Apps"))
            .setMultiChoiceItems(names, checked) { _, which, isChecked ->
                config.setPackageProtected(apps[which].first, isChecked)
                refreshProtectedCount()
            }
            .setPositiveButton(tr("Tamam", "Done"), null)
            .show()
    }

    private fun refreshPermissionsUi() {
        val accOn = isAccessibilityEnabled()
        accessibilityStatusBadge.text = if (accOn) tr("Açık", "On") else tr("Ayarla", "Set")
        accessibilityStatusBadge.setTextColor(Color.parseColor(if (accOn) "#34D399" else "#FBBF24"))

        val ovOn = Settings.canDrawOverlays(this)
        overlayStatusBadge.text = if (ovOn) tr("Açık", "On") else tr("Ayarla", "Set")
        overlayStatusBadge.setTextColor(Color.parseColor(if (ovOn) "#34D399" else "#FBBF24"))

        val pm = getSystemService(Context.POWER_SERVICE) as PowerManager
        val batOk = pm.isIgnoringBatteryOptimizations(packageName)
        batteryStatusBadge.text = if (batOk) tr("Muaf", "Exempt") else tr("Ayarla", "Set")
        batteryStatusBadge.setTextColor(Color.parseColor(if (batOk) "#34D399" else "#A1A1AA"))
    }

    private fun updateConnectionStateUi(state: String) {
        val dot = statusDot.background as? GradientDrawable
        when (state) {
            "connected" -> {
                dot?.setColor(Color.parseColor("#34D399"))
                statusText.text = tr("Bağlı", "Connected")
                primaryConnectBtn.text = tr("Bağlantıyı Kes", "Disconnect")
            }
            "connecting", "reconnecting" -> {
                dot?.setColor(Color.parseColor("#FBBF24"))
                statusText.text = tr("Bağlanıyor", "Connecting")
                primaryConnectBtn.text = tr("Durdur", "Stop")
            }
            else -> {
                dot?.setColor(Color.parseColor("#52525B"))
                statusText.text = tr("Kapalı", "Off")
                primaryConnectBtn.text = tr("Bağlan", "Connect")
            }
        }
    }

    private fun isAccessibilityEnabled(): Boolean {
        val am = getSystemService(Context.ACCESSIBILITY_SERVICE) as AccessibilityManager
        val enabled = am.getEnabledAccessibilityServiceList(AccessibilityServiceInfo.FEEDBACK_ALL_MASK)
        return enabled.any { it.resolveInfo.serviceInfo.packageName == packageName }
    }

    private fun openAccessibilitySettings() {
        startActivity(Intent(Settings.ACTION_ACCESSIBILITY_SETTINGS))
    }

    private fun openOverlaySettings() {
        val intent = Intent(Settings.ACTION_MANAGE_OVERLAY_PERMISSION, Uri.parse("package:$packageName"))
        startActivity(intent)
    }

    private fun requestBatteryIgnore() {
        try {
            val intent = Intent(Settings.ACTION_REQUEST_IGNORE_BATTERY_OPTIMIZATIONS, Uri.parse("package:$packageName"))
            startActivity(intent)
        } catch (_: Exception) {
            startActivity(Intent(Settings.ACTION_IGNORE_BATTERY_OPTIMIZATION_SETTINGS))
        }
    }

    private fun copyText(value: String, msg: String) {
        val cm = getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
        cm.setPrimaryClip(ClipData.newPlainText("gemini_mcp", value))
        toast(msg)
    }

    private fun toast(msg: String) {
        Toast.makeText(this, msg, Toast.LENGTH_SHORT).show()
    }

    private fun dp(v: Int): Int = (v * resources.displayMetrics.density).toInt()
}
