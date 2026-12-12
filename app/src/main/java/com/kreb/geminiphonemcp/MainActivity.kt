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

    private val segmentViews = mutableMapOf<PermissionMode, TextView>()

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

        setContentView(buildMinimalistUi())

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
                text = "${config.deviceName} · v1.4.0"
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
            text = "Kapalı"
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
                val cur = pairingCodeText.text.toString()
                if (!cur.contains("-") || cur.startsWith("-")) {
                    generatePairingCode()
                } else {
                    copyText(cur, "Eşleştirme kodu kopyalandı")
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
            text = "Yeni eşleştirme kodu için dokunun · 10 dk geçerli"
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
            text = "Bağlan"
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
                    toast("Önce Erişilebilirlik iznini açın.")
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

        heroActions.addView(makeTonalButton("Yeni Kod", 1f) {
            generatePairingCode()
        }.apply {
            (layoutParams as LinearLayout.LayoutParams).marginEnd = dp(8)
        })

        heroActions.addView(makeTonalButton("URL", 0.65f) {
            copyText("${config.relayUrl}/mcp", "MCP URL panoya kopyalandı")
        })

        heroSurface.addView(heroActions)
        root.addView(heroSurface)

        root.addView(makeSectionLabel("İZİN MODU"))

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
                text = mode.shortTr
                textSize = 13f
                typeface = Typeface.create("sans-serif-medium", Typeface.BOLD)
                gravity = Gravity.CENTER
                setPadding(dp(8), dp(10), dp(8), dp(10))
                layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f)
                setOnClickListener {
                    config.permissionMode = mode
                    refreshModeSegments()
                }
            }
            segmentViews[mode] = seg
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

        root.addView(makeSectionLabel("KONTROL & DENEYİM"))

        val expGroup = makeGroupedSurface()
        expGroup.addView(makeSwitchRow(
            "Hızlı Gemini Barı",
            "Ekran kenarında ince tutamaç · Otomatik @Gemini Phone Mcp ekler",
            config.chatBubbleEnabled
        ) { checked ->
            config.chatBubbleEnabled = checked
            GeminiAccessibilityService.instance?.refreshChatBubbleState()
            toast(if (checked) "Hızlı Gemini tutamacı açıldı" else "Hızlı Gemini tutamacı kapatıldı")
        })
        expGroup.addView(makeDivider())
        expGroup.addView(makeSwitchRow(
            "Simgeye Tıklayarak Aç",
            "Uygulamaları ana ekranda bulup imleçle dokunarak açar",
            config.visualAppTapEnabled
        ) { checked ->
            config.visualAppTapEnabled = checked
        })
        expGroup.addView(makeDivider())
        expGroup.addView(makeActionRow(
            "Hızlı Barı Şimdi Aç",
            "Ekranın altında Gemini'a sorun çubuğunu göster",
            null
        ) {
            val svc = GeminiAccessibilityService.instance
            if (svc == null) {
                toast("Önce Erişilebilirlik iznini açın.")
                openAccessibilitySettings()
            } else if (!Settings.canDrawOverlays(this)) {
                toast("Üstte gösterme iznini açın.")
                openOverlaySettings()
            } else {
                config.chatBubbleEnabled = true
                svc.openQuickGeminiBar()
            }
        })
        expGroup.addView(makeDivider())
        expGroup.addView(makeActionRow(
            "İmleç Animasyonlarını Test Et",
            "Tarama, dokunma, kaydırma, basılı tutma ve tik özeti demosu",
            null
        ) {
            val svc = GeminiAccessibilityService.instance
            if (svc == null) {
                toast("Önce Erişilebilirlik iznini açın.")
                openAccessibilitySettings()
            } else if (!Settings.canDrawOverlays(this)) {
                toast("Üstte gösterme iznini açın.")
                openOverlaySettings()
            } else {
                svc.runVisualDemo()
            }
        })
        root.addView(expGroup)

        root.addView(makeSectionLabel("GÜVENLİK & GİZLİLİK"))

        val secGroup = makeGroupedSurface()
        secGroup.addView(makeSwitchRow(
            "Gizlilik Kalkanı",
            "Şifre, kart no, IBAN, TCKN ve OTP kodlarını cihazda maskeler",
            config.privacyShieldEnabled
        ) { checked ->
            config.privacyShieldEnabled = checked
        })
        secGroup.addView(makeDivider())
        protectedCountBadge = TextView(this).apply {
            setTextColor(Color.parseColor("#71717A"))
            textSize = 12f
        }
        secGroup.addView(makeActionRow(
            "Korumalı Uygulamalar",
            "Bankacılık ve finans uygulamalarında imleç üstü onay",
            protectedCountBadge
        ) {
            showProtectedAppsDialog()
        })
        secGroup.addView(makeDivider())
        secGroup.addView(makeDestructiveRow("Tüm Oturumları Sıfırla") {
            revokeAllSessions()
        })
        root.addView(secGroup)

        root.addView(makeSectionLabel("CİHAZ İZİNLERİ"))

        val permGroup = makeGroupedSurface()
        accessibilityStatusBadge = makeStatusBadge()
        overlayStatusBadge = makeStatusBadge()
        batteryStatusBadge = makeStatusBadge()

        permGroup.addView(makeActionRow(
            "Erişilebilirlik Servisi",
            "Ekran okuma ve imleç tıklamaları için gerekli",
            accessibilityStatusBadge
        ) { openAccessibilitySettings() })
        permGroup.addView(makeDivider())
        permGroup.addView(makeActionRow(
            "Üstte Gösterme",
            "İmleç, hızlı bar ve onay kartı için gerekli",
            overlayStatusBadge
        ) { openOverlaySettings() })
        permGroup.addView(makeDivider())
        permGroup.addView(makeActionRow(
            "Pil Kısıtlaması",
            "Arka planda bağlantının kopmaması için önerilir",
            batteryStatusBadge
        ) { requestBatteryIgnore() })
        root.addView(permGroup)

        root.addView(TextView(this).apply {
            text = "Android 13+ / Xiaomi cihazlarda Erişilebilirlik anahtarı kapalı görünürse: Uygulama Bilgileri → Sağ üst 3 nokta → Kısıtlı ayarlara izin ver."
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
        for ((mode, tv) in segmentViews) {
            if (mode == selected) {
                tv.background = ContextCompat.getDrawable(this, R.drawable.bg_seg_active)
                tv.setTextColor(Color.parseColor("#09090B"))
            } else {
                tv.background = null
                tv.setTextColor(Color.parseColor("#A1A1AA"))
            }
        }
        modeDescText.text = "${selected.titleTr}: ${selected.subtitleTr}"
    }

    private fun refreshProtectedCount() {
        protectedCountBadge.text = "${config.getProtectedPackages().size} uygulama"
    }

    private fun generatePairingCode() {
        pairingCodeText.text = "..."
        uiScope.launch {
            val res = httpHelper.createPairingCode()
            if (res.ok) {
                pairingCodeText.text = res.code
                pairingSubText.text = "Panoya kopyalandı · Gemini '+ Custom' ekranına girin"
                copyText(res.code, "Eşleştirme kodu panoya kopyalandı")
                GeminiAccessibilityService.instance?.startRelay()
            } else {
                pairingCodeText.text = "HATA"
                pairingSubText.text = res.error
            }
        }
    }

    private fun revokeAllSessions() {
        AlertDialog.Builder(this)
            .setTitle("Oturumları Sıfırla")
            .setMessage("Bağlı tüm Gemini MCP oturumları iptal edilecek ve cihaz anahtarı yenilenecek. Devam edilsin mi?")
            .setPositiveButton("Sıfırla") { _, _ ->
                uiScope.launch {
                    httpHelper.revokeAllSessions()
                    config.rotateDeviceSecret()
                    config.clearTempAllows()
                    GeminiAccessibilityService.instance?.stopRelay()
                    pairingCodeText.text = "---- ----"
                    pairingSubText.text = "Tüm oturumlar iptal edildi · Yeni kod oluşturun"
                    toast("Oturumlar sıfırlandı")
                }
            }
            .setNegativeButton("Vazgeç", null)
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
            .setTitle("Korumalı Uygulamalar")
            .setMultiChoiceItems(names, checked) { _, which, isChecked ->
                config.setPackageProtected(apps[which].first, isChecked)
                refreshProtectedCount()
            }
            .setPositiveButton("Tamam", null)
            .show()
    }

    private fun refreshPermissionsUi() {
        val accOn = isAccessibilityEnabled()
        accessibilityStatusBadge.text = if (accOn) "Açık" else "Ayarla"
        accessibilityStatusBadge.setTextColor(Color.parseColor(if (accOn) "#34D399" else "#FBBF24"))

        val ovOn = Settings.canDrawOverlays(this)
        overlayStatusBadge.text = if (ovOn) "Açık" else "Ayarla"
        overlayStatusBadge.setTextColor(Color.parseColor(if (ovOn) "#34D399" else "#FBBF24"))

        val pm = getSystemService(Context.POWER_SERVICE) as PowerManager
        val batOk = pm.isIgnoringBatteryOptimizations(packageName)
        batteryStatusBadge.text = if (batOk) "Muaf" else "Ayarla"
        batteryStatusBadge.setTextColor(Color.parseColor(if (batOk) "#34D399" else "#A1A1AA"))
    }

    private fun updateConnectionStateUi(state: String) {
        val dot = statusDot.background as? GradientDrawable
        when (state) {
            "connected" -> {
                dot?.setColor(Color.parseColor("#34D399"))
                statusText.text = "Bağlı"
                primaryConnectBtn.text = "Bağlantıyı Kes"
            }
            "connecting", "reconnecting" -> {
                dot?.setColor(Color.parseColor("#FBBF24"))
                statusText.text = "Bağlanıyor"
                primaryConnectBtn.text = "Durdur"
            }
            else -> {
                dot?.setColor(Color.parseColor("#52525B"))
                statusText.text = "Kapalı"
                primaryConnectBtn.text = "Bağlan"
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
