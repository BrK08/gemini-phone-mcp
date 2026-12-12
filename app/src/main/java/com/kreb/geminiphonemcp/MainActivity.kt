package com.kreb.geminiphonemcp

import android.Manifest
import android.accessibilityservice.AccessibilityServiceInfo
import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.graphics.Color
import android.graphics.Typeface
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.os.PowerManager
import android.provider.Settings
import android.text.InputType
import android.view.Gravity
import android.view.View
import android.view.accessibility.AccessibilityManager
import android.widget.EditText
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
    private lateinit var pairingHintText: TextView
    private lateinit var accessibilityStatusBadge: TextView
    private lateinit var overlayStatusBadge: TextView
    private lateinit var batteryStatusBadge: TextView
    private lateinit var toggleConnectBtn: TextView
    private lateinit var apiKeyStatusText: TextView

    private val modeCards = mutableMapOf<PermissionMode, LinearLayout>()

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

        setContentView(buildDashboardUi())

        GeminiAccessibilityService.onStatusListener = { state ->
            runOnUiThread { updateConnectionBadge(state) }
        }
    }

    override fun onResume() {
        super.onResume()
        refreshPermissionsUi()
        refreshApiKeyBadge()
        updateConnectionBadge(GeminiAccessibilityService.connectionState)
    }

    override fun onDestroy() {
        super.onDestroy()
        GeminiAccessibilityService.onStatusListener = null
        uiScope.cancel()
    }

    private fun buildDashboardUi(): View {
        val scroll = ScrollView(this).apply {
            setBackgroundColor(ContextCompat.getColor(context, R.color.bg_dark))
            isVerticalScrollBarEnabled = false
        }

        val root = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(18), dp(22), dp(18), dp(36))
        }
        scroll.addView(root)

        val headerRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT
            ).apply { bottomMargin = dp(18) }
        }

        val logoWrap = LinearLayout(this).apply {
            gravity = Gravity.CENTER
            background = ContextCompat.getDrawable(context, R.drawable.bg_card)
            layoutParams = LinearLayout.LayoutParams(dp(48), dp(48)).apply { marginEnd = dp(12) }
            addView(ImageView(context).apply {
                setImageResource(R.drawable.ic_gemini_sparkle)
                layoutParams = LinearLayout.LayoutParams(dp(26), dp(26))
            })
        }
        headerRow.addView(logoWrap)

        val titleCol = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f)
            addView(TextView(context).apply {
                text = "Gemini Phone MCP"
                setTextColor(Color.parseColor("#F8FAFC"))
                textSize = 20f
                typeface = Typeface.DEFAULT_BOLD
            })
            addView(TextView(context).apply {
                text = "v1.1 · ${config.deviceName}"
                setTextColor(Color.parseColor("#94A3B8"))
                textSize = 12.5f
            })
        }
        headerRow.addView(titleCol)

        val statusPill = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            background = ContextCompat.getDrawable(context, R.drawable.bg_btn_outline)
            setPadding(dp(10), dp(6), dp(10), dp(6))
        }
        statusDot = View(this).apply {
            layoutParams = LinearLayout.LayoutParams(dp(8), dp(8)).apply { marginEnd = dp(6) }
            setBackgroundColor(Color.parseColor("#64748B"))
        }
        statusText = TextView(this).apply {
            text = "Kapalı"
            setTextColor(Color.parseColor("#CBD5E1"))
            textSize = 11.5f
            typeface = Typeface.DEFAULT_BOLD
        }
        statusPill.addView(statusDot)
        statusPill.addView(statusText)
        headerRow.addView(statusPill)
        root.addView(headerRow)

        val pairCard = makeCard()
        pairCard.addView(makeSectionHeader(R.drawable.ic_link, "Gemini Bağlantısı & Eşleştirme", "#60A5FA"))

        val codeBox = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            gravity = Gravity.CENTER
            background = ContextCompat.getDrawable(context, R.drawable.bg_code_box)
            setPadding(dp(16), dp(14), dp(16), dp(14))
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT
            ).apply { topMargin = dp(10); bottomMargin = dp(12) }
        }
        pairingCodeText = TextView(this).apply {
            text = "---- ----"
            setTextColor(Color.parseColor("#F8FAFC"))
            textSize = 26f
            letterSpacing = 0.16f
            typeface = Typeface.MONOSPACE
            gravity = Gravity.CENTER
        }
        pairingHintText = TextView(this).apply {
            text = "Gemini '+ Custom' eklerken bu 8 haneli kodu girin (10 dk geçerli)."
            setTextColor(Color.parseColor("#94A3B8"))
            textSize = 11.5f
            gravity = Gravity.CENTER
            setPadding(0, dp(4), 0, 0)
        }
        codeBox.addView(pairingCodeText)
        codeBox.addView(pairingHintText)
        pairCard.addView(codeBox)

        val pairButtons = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT
            ).apply { bottomMargin = dp(8) }
        }
        pairButtons.addView(makeIconButton("Kod Oluştur", R.drawable.ic_refresh, R.drawable.bg_btn_primary, true) {
            generatePairingCode()
        }.apply {
            (layoutParams as LinearLayout.LayoutParams).marginEnd = dp(8)
        })
        pairButtons.addView(makeIconButton("MCP URL Kopyala", R.drawable.ic_copy, R.drawable.bg_btn_outline, false) {
            copyText("${config.relayUrl}/mcp", "MCP URL kopyalandı")
        })
        pairCard.addView(pairButtons)

        val controlRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
        }
        val connectWrap = makeIconButton("Bağlan / Durdur", R.drawable.ic_gemini_sparkle, R.drawable.bg_btn_outline, false) {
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
        }.apply {
            (layoutParams as LinearLayout.LayoutParams).marginEnd = dp(8)
        }
        toggleConnectBtn = connectWrap.getChildAt(1) as TextView
        controlRow.addView(connectWrap)

        controlRow.addView(makeIconButton("Oturumları Sıfırla", R.drawable.ic_lock, R.drawable.bg_btn_outline, false) {
            revokeAllSessions()
        })
        pairCard.addView(controlRow)
        root.addView(pairCard)

        val bubbleCard = makeCard()
        bubbleCard.addView(makeSectionHeader(R.drawable.ic_chat, "Yüzen Sohbet Balonu (Gemini'yi Açmadan)", "#818CF8"))

        bubbleCard.addView(
            makeSwitchRow(
                "Yüzen Sohbet Balonunu Göster",
                "Herhangi bir uygulamanın üstünde duran Gemini balonu ile çıkmadan komut gönder.",
                config.chatBubbleEnabled
            ) { checked ->
                config.chatBubbleEnabled = checked
                GeminiAccessibilityService.instance?.refreshChatBubbleState()
                toast(if (checked) "Yüzen sohbet balonu açıldı" else "Yüzen sohbet balonu gizlendi")
            }
        )

        bubbleCard.addView(
            makeSwitchRow(
                "Uygulamaları Ekrandan Tıklayarak Aç",
                "Uygulama açarken ana ekranda simgeyi bulursa imleci üstüne götürüp dokunur.",
                config.visualAppTapEnabled
            ) { checked ->
                config.visualAppTapEnabled = checked
                toast(if (checked) "Görsel simge tıklama açık" else "Doğrudan hızlı açılış aktif")
            }
        )

        apiKeyStatusText = TextView(this).apply {
            textSize = 12f
            setPadding(0, dp(4), 0, dp(10))
        }
        bubbleCard.addView(apiKeyStatusText)

        val bubbleBtnRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
        }
        bubbleBtnRow.addView(makeIconButton("API Key Ayarla", R.drawable.ic_lock, R.drawable.bg_btn_outline, false) {
            showApiKeyDialog()
        }.apply {
            (layoutParams as LinearLayout.LayoutParams).marginEnd = dp(8)
        })
        bubbleBtnRow.addView(makeIconButton("Balonu Aç", R.drawable.ic_chat, R.drawable.bg_btn_primary, true) {
            val svc = GeminiAccessibilityService.instance
            if (svc == null) {
                toast("Önce Erişilebilirlik iznini açın.")
                openAccessibilitySettings()
            } else if (!Settings.canDrawOverlays(this)) {
                toast("Üstte gösterme iznini açın.")
                openOverlaySettings()
            } else {
                config.chatBubbleEnabled = true
                svc.openFloatingChat()
            }
        })
        bubbleCard.addView(bubbleBtnRow)
        root.addView(bubbleCard)

        val modeCard = makeCard()
        modeCard.addView(makeSectionHeader(R.drawable.ic_shield_lock, "İzin Modu", "#A855F7"))
        modeCard.addView(makeModeRow(PermissionMode.FULL_AUTO, R.drawable.ic_bolt))
        modeCard.addView(makeModeRow(PermissionMode.SEMI_AUTO, R.drawable.ic_tune))
        modeCard.addView(makeModeRow(PermissionMode.RESTRICTIVE, R.drawable.ic_lock))
        refreshModeSelection()
        root.addView(modeCard)

        val shieldCard = makeCard()
        shieldCard.addView(makeSectionHeader(R.drawable.ic_eye_off, "Gizlilik Kalkanı & Banka Koruması", "#38BDF8"))

        shieldCard.addView(
            makeSwitchRow(
                "Şifreler ve Önemli Bilgileri Göremesin",
                "Şifre alanları, kart no, IBAN, TCKN, CVV ve SMS OTP kodları telefonunuzdan çıkmadan maskelenir.",
                config.privacyShieldEnabled
            ) { checked ->
                config.privacyShieldEnabled = checked
                toast(if (checked) "Gizlilik kalkanı aktif" else "Gizlilik kalkanı kapatıldı")
            }
        )

        val shieldButtons = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
        }
        shieldButtons.addView(makeIconButton("Korumalı Uygulamalar", R.drawable.ic_apps, R.drawable.bg_btn_outline, false) {
            showProtectedAppsDialog()
        }.apply {
            (layoutParams as LinearLayout.LayoutParams).marginEnd = dp(8)
        })
        shieldButtons.addView(makeIconButton("İmleci Test Et", R.drawable.ic_gemini_sparkle, R.drawable.bg_btn_primary, true) {
            val svc = GeminiAccessibilityService.instance
            if (svc == null) {
                toast("İmleç demosu için Erişilebilirlik iznini açın.")
                openAccessibilitySettings()
            } else if (!Settings.canDrawOverlays(this)) {
                toast("Üstte gösterme iznini açın.")
                openOverlaySettings()
            } else {
                svc.runVisualDemo()
            }
        })
        shieldCard.addView(shieldButtons)
        root.addView(shieldCard)

        val permCard = makeCard()
        permCard.addView(makeSectionHeader(R.drawable.ic_settings, "Cihaz İzinleri (Tüm Telefonlar)", "#22C55E"))

        accessibilityStatusBadge = TextView(this)
        overlayStatusBadge = TextView(this)
        batteryStatusBadge = TextView(this)

        permCard.addView(makeChecklistRow(
            "Erişilebilirlik Servisi",
            "Ekran okuma ve tıklama için zorunlu",
            accessibilityStatusBadge
        ) { openAccessibilitySettings() })

        permCard.addView(makeChecklistRow(
            "Diğer Uygulamaların Üstünde Göster",
            "Gemini imleci, balon ve onay kartı için zorunlu",
            overlayStatusBadge
        ) { openOverlaySettings() })

        permCard.addView(makeChecklistRow(
            "Pil Optimizasyonunu Kapat",
            "Xiaomi / Samsung arka planda kapatmasın",
            batteryStatusBadge
        ) { requestBatteryIgnore() })

        permCard.addView(TextView(this).apply {
            text = "Android 13+ / Xiaomi (MIUI/HyperOS) Notu: Erişilebilirlik ayarı gri görünürse Uygulama Bilgileri > Sağ üst 3 nokta > 'Kısıtlı ayarlara izin ver' seçeneğini açın."
            setTextColor(Color.parseColor("#94A3B8"))
            textSize = 11.5f
            setPadding(0, dp(10), 0, 0)
        })
        root.addView(permCard)

        return scroll
    }

    private fun makeSwitchRow(
        title: String,
        subtitle: String,
        initial: Boolean,
        onToggle: (Boolean) -> Unit
    ): LinearLayout {
        val switchRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(0, dp(10), 0, dp(8))
        }
        val switchLabels = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f).apply {
                marginEnd = dp(10)
            }
            addView(TextView(context).apply {
                text = title
                setTextColor(Color.parseColor("#F1F5F9"))
                textSize = 13.5f
                typeface = Typeface.DEFAULT_BOLD
            })
            addView(TextView(context).apply {
                text = subtitle
                setTextColor(Color.parseColor("#94A3B8"))
                textSize = 11.5f
                setPadding(0, dp(2), 0, 0)
            })
        }
        val sw = SwitchCompat(this).apply {
            isChecked = initial
            setOnCheckedChangeListener { _, checked -> onToggle(checked) }
        }
        switchRow.addView(switchLabels)
        switchRow.addView(sw)
        return switchRow
    }

    private fun showApiKeyDialog() {
        val container = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(20), dp(14), dp(20), dp(6))
        }
        val info = TextView(this).apply {
            text = "Balon içinden Gemini uygulamasını açmadan doğrudan komut çalıştırmak için ücretsiz Google AI Studio API anahtarını (AIza...) gir:"
            textSize = 12.5f
            setPadding(0, 0, 0, dp(10))
        }
        val input = EditText(this).apply {
            hint = "AIzaSy..."
            setText(config.geminiApiKey)
            inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_VISIBLE_PASSWORD
        }
        container.addView(info)
        container.addView(input)

        AlertDialog.Builder(this)
            .setTitle("Gemini API Anahtarı (AI Studio)")
            .setView(container)
            .setPositiveButton("Kaydet") { _, _ ->
                config.geminiApiKey = input.text?.toString().orEmpty()
                refreshApiKeyBadge()
                toast(if (config.geminiApiKey.isNotBlank()) "API anahtarı kaydedildi" else "API anahtarı temizlendi")
            }
            .setNeutralButton("AI Studio'yu Aç") { _, _ ->
                startActivity(Intent(Intent.ACTION_VIEW, Uri.parse("https://aistudio.google.com/apikey")))
            }
            .setNegativeButton("İptal", null)
            .show()
    }

    private fun refreshApiKeyBadge() {
        val key = config.geminiApiKey
        if (key.isNotBlank()) {
            val masked = if (key.length > 8) "${key.take(6)}••••${key.takeLast(4)}" else "••••"
            apiKeyStatusText.text = "Balon İçi Direkt Gemini: Aktif ($masked · ${config.geminiModel})"
            apiKeyStatusText.setTextColor(Color.parseColor("#4ADE80"))
        } else {
            apiKeyStatusText.text = "Balon İçi Direkt Gemini: API anahtarı girilmedi (ücretsiz AI Studio anahtarı ekleyebilirsin)."
            apiKeyStatusText.setTextColor(Color.parseColor("#FBBF24"))
        }
    }

    private fun makeCard(): LinearLayout = LinearLayout(this).apply {
        orientation = LinearLayout.VERTICAL
        background = ContextCompat.getDrawable(context, R.drawable.bg_card)
        setPadding(dp(16), dp(14), dp(16), dp(14))
        layoutParams = LinearLayout.LayoutParams(
            LinearLayout.LayoutParams.MATCH_PARENT,
            LinearLayout.LayoutParams.WRAP_CONTENT
        ).apply { bottomMargin = dp(14) }
    }

    private fun makeSectionHeader(iconRes: Int, title: String, tintHex: String): LinearLayout {
        return LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            addView(ImageView(context).apply {
                setImageResource(iconRes)
                setColorFilter(Color.parseColor(tintHex))
                layoutParams = LinearLayout.LayoutParams(dp(19), dp(19)).apply { marginEnd = dp(8) }
            })
            addView(TextView(context).apply {
                text = title
                setTextColor(Color.parseColor("#F1F5F9"))
                textSize = 15f
                typeface = Typeface.DEFAULT_BOLD
            })
        }
    }

    private fun makeIconButton(
        text: String,
        iconRes: Int,
        bgRes: Int,
        isPrimary: Boolean,
        onClick: () -> Unit
    ): LinearLayout {
        return LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER
            background = ContextCompat.getDrawable(context, bgRes)
            setPadding(dp(12), dp(11), dp(12), dp(11))
            layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f)
            addView(ImageView(context).apply {
                setImageResource(iconRes)
                if (!isPrimary) setColorFilter(Color.parseColor("#CBD5E1"))
                layoutParams = LinearLayout.LayoutParams(dp(16), dp(16)).apply { marginEnd = dp(6) }
            })
            addView(TextView(context).apply {
                this.text = text
                setTextColor(if (isPrimary) Color.WHITE else Color.parseColor("#E2E8F0"))
                textSize = 12.5f
                typeface = Typeface.DEFAULT_BOLD
                maxLines = 1
            })
            setOnClickListener { onClick() }
        }
    }

    private fun makeModeRow(mode: PermissionMode, iconRes: Int): LinearLayout {
        val row = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(dp(12), dp(11), dp(12), dp(11))
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT
            ).apply { topMargin = dp(9) }
            addView(ImageView(context).apply {
                setImageResource(iconRes)
                setColorFilter(Color.parseColor("#93C5FD"))
                layoutParams = LinearLayout.LayoutParams(dp(20), dp(20)).apply { marginEnd = dp(10) }
            })
            addView(LinearLayout(context).apply {
                orientation = LinearLayout.VERTICAL
                layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f)
                addView(TextView(context).apply {
                    text = mode.titleTr
                    setTextColor(Color.parseColor("#F8FAFC"))
                    textSize = 13.5f
                    typeface = Typeface.DEFAULT_BOLD
                })
                addView(TextView(context).apply {
                    text = mode.subtitleTr
                    setTextColor(Color.parseColor("#94A3B8"))
                    textSize = 11.5f
                })
            })
            setOnClickListener {
                config.permissionMode = mode
                refreshModeSelection()
                toast("Mod değiştirildi: ${mode.titleTr}")
            }
        }
        modeCards[mode] = row
        return row
    }

    private fun refreshModeSelection() {
        val selected = config.permissionMode
        for ((mode, view) in modeCards) {
            view.background = ContextCompat.getDrawable(
                this,
                if (mode == selected) R.drawable.bg_mode_selected else R.drawable.bg_mode_unselected
            )
        }
    }

    private fun makeChecklistRow(
        title: String,
        subtitle: String,
        badge: TextView,
        onClick: () -> Unit
    ): LinearLayout {
        badge.apply {
            textSize = 11.5f
            typeface = Typeface.DEFAULT_BOLD
            setPadding(dp(10), dp(4), dp(10), dp(4))
        }
        return LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(0, dp(10), 0, dp(6))
            addView(LinearLayout(context).apply {
                orientation = LinearLayout.VERTICAL
                layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f)
                addView(TextView(context).apply {
                    text = title
                    setTextColor(Color.parseColor("#F1F5F9"))
                    textSize = 13.5f
                    typeface = Typeface.DEFAULT_BOLD
                })
                addView(TextView(context).apply {
                    text = subtitle
                    setTextColor(Color.parseColor("#94A3B8"))
                    textSize = 11.5f
                })
            })
            addView(badge)
            setOnClickListener { onClick() }
        }
    }

    private fun generatePairingCode() {
        pairingCodeText.text = "..."
        uiScope.launch {
            val res = httpHelper.createPairingCode()
            if (res.ok) {
                pairingCodeText.text = res.code
                pairingHintText.text = "Kod hazır! Gemini '+ Custom' ekranında bu kodu girin (10 dk geçerli)."
                copyText(res.code, "Eşleştirme kodu panoya kopyalandı")
                GeminiAccessibilityService.instance?.startRelay()
            } else {
                pairingCodeText.text = "HATA"
                pairingHintText.text = res.error
            }
        }
    }

    private fun revokeAllSessions() {
        uiScope.launch {
            httpHelper.revokeAllSessions()
            config.rotateDeviceSecret()
            config.clearTempAllows()
            GeminiAccessibilityService.instance?.stopRelay()
            pairingCodeText.text = "---- ----"
            toast("Tüm Gemini oturumları iptal edildi. Yeni kod oluşturun.")
        }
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
            }
            .setPositiveButton("Tamam", null)
            .show()
    }

    private fun refreshPermissionsUi() {
        val accOn = isAccessibilityEnabled()
        accessibilityStatusBadge.text = if (accOn) "Açık" else "Aç"
        accessibilityStatusBadge.setTextColor(Color.parseColor(if (accOn) "#4ADE80" else "#FBBF24"))

        val ovOn = Settings.canDrawOverlays(this)
        overlayStatusBadge.text = if (ovOn) "Açık" else "Aç"
        overlayStatusBadge.setTextColor(Color.parseColor(if (ovOn) "#4ADE80" else "#FBBF24"))

        val pm = getSystemService(Context.POWER_SERVICE) as PowerManager
        val batOk = pm.isIgnoringBatteryOptimizations(packageName)
        batteryStatusBadge.text = if (batOk) "Muaf" else "Ayarla"
        batteryStatusBadge.setTextColor(Color.parseColor(if (batOk) "#4ADE80" else "#94A3B8"))
    }

    private fun updateConnectionBadge(state: String) {
        when (state) {
            "connected" -> {
                statusDot.setBackgroundColor(Color.parseColor("#22C55E"))
                statusText.text = "Bağlı"
                toggleConnectBtn.text = "Bağlantıyı Kes"
            }
            "connecting", "reconnecting" -> {
                statusDot.setBackgroundColor(Color.parseColor("#F59E0B"))
                statusText.text = "Bağlanıyor"
                toggleConnectBtn.text = "Durdur"
            }
            else -> {
                statusDot.setBackgroundColor(Color.parseColor("#64748B"))
                statusText.text = "Kapalı"
                toggleConnectBtn.text = "Bağlan"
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
