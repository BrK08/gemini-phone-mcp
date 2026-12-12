package com.kreb.geminiphonemcp.security

import android.content.Context
import android.content.SharedPreferences
import android.os.Build
import java.security.SecureRandom
import java.util.UUID

enum class AppLanguage(val code: String, val shortLabel: String) {
    TR("tr", "Türkçe"),
    EN("en", "English");

    companion object {
        fun fromCode(code: String?): AppLanguage =
            entries.firstOrNull { it.code.equals(code, ignoreCase = true) } ?: TR
    }
}

enum class PermissionMode(
    val wireName: String,
    val shortTr: String,
    val titleTr: String,
    val subtitleTr: String,
    val shortEn: String,
    val titleEn: String,
    val subtitleEn: String
) {
    FULL_AUTO(
        "full_auto",
        "Tam",
        "Tam Otomatik",
        "Normal işlemleri direkt uygular; bankacılık ve sistem ayarlarında yine imleç üstü onay ister.",
        "Full",
        "Full Auto",
        "Runs standard actions directly; still prompts on-cursor for banking and system settings."
    ),
    SEMI_AUTO(
        "semi_auto",
        "Yarı",
        "Yarı Otomatik",
        "Gezinme ve normal tıklamalar serbest; yazı yazma, gönder/sil ve bankacılıkta onay ister.",
        "Semi",
        "Semi Auto",
        "Navigation and normal taps run freely; asks approval for typing, send/delete, and banking."
    ),
    RESTRICTIVE(
        "restrictive",
        "Sıkı",
        "Kısıtlayıcı",
        "Her tıklama, kaydırma, yazı ve uygulama açılışında onay ister; bankacılık ekstra korumalıdır.",
        "Strict",
        "Restrictive",
        "Prompts before every tap, swipe, typing, and app launch; banking has extra protection."
    );

    fun shortLabel(lang: AppLanguage): String = if (lang == AppLanguage.EN) shortEn else shortTr
    fun title(lang: AppLanguage): String = if (lang == AppLanguage.EN) titleEn else titleTr
    fun subtitle(lang: AppLanguage): String = if (lang == AppLanguage.EN) subtitleEn else subtitleTr

    companion object {
        fun fromWire(value: String?): PermissionMode =
            entries.firstOrNull { it.wireName == value } ?: SEMI_AUTO
    }
}

class SecurityConfig(context: Context) {
    private val prefs: SharedPreferences =
        context.applicationContext.getSharedPreferences("gemini_phone_mcp_secure", Context.MODE_PRIVATE)

    companion object {
        const val DEFAULT_RELAY_URL = "https://gemini-phone-mcp.growacc-market.workers.dev"

        val DEFAULT_PROTECTED_PACKAGES: Set<String> = setOf(
            "com.ziraat.ziraatmobil",
            "com.garanti.cepsubesi",
            "com.pozitron.iscep",
            "com.akbank.android.apps.akbank_direkt",
            "com.ykb.android",
            "com.vakifbank.mobile",
            "com.halkbank.mobil",
            "com.finansbank.mobile.cepsube",
            "com.enpara.cep",
            "com.denizbank.mobildeniz",
            "com.teb",
            "com.ingbanktr.ingmobil",
            "com.kuveytturk.mobil",
            "com.albarakaturk.mobil",
            "com.turkiyefinans.mobil",
            "com.odeabank.mobile",
            "com.fibabanka.mobil",
            "com.papara.android",
            "com.tosla.android",
            "com.ininal.wallet",
            "com.paycell.android",
            "com.iyzico.android",
            "com.midas.android",
            "com.btcturk.pro",
            "com.paribu.app",
            "com.binance.dev",
            "tr.gov.turkiye.edevlet.kapisi",
            "tr.gov.saglik.enabiz",
            "com.google.android.apps.authenticator2",
            "com.azure.authenticator",
            "com.authy.authy",
            "com.x8bit.bitwarden",
            "com.onepassword.android",
            "keepass2android.keepass2android",
            "com.google.android.apps.walletnfcrel",
            "com.android.vending"
        )

        val SYSTEM_SETTINGS_PACKAGES: Set<String> = setOf(
            "com.android.settings",
            "com.miui.securitycenter",
            "com.samsung.android.lool",
            "com.google.android.permissioncontroller",
            "com.android.permissioncontroller",
            "com.android.packageinstaller"
        )

        val SENSITIVE_KEYWORDS: List<String> = listOf(
            "gönder", "gonder", "send", "sil", "delete", "kaldır", "kaldir", "remove",
            "öde", "ode", "pay", "satın al", "satin al", "buy", "purchase",
            "transfer", "havale", "eft", "fast", "onayla", "confirm", "paylaş", "paylas",
            "share", "çıkış", "cikis", "logout", "sıfırla", "sifirla", "reset",
            "izin ver", "allow", "yetkilendir", "yükle", "yukle", "install"
        )
    }

    val deviceId: String
        get() {
            var id = prefs.getString("device_id", null)
            if (id.isNullOrBlank()) {
                id = UUID.randomUUID().toString()
                prefs.edit().putString("device_id", id).apply()
            }
            return id
        }

    val deviceSecret: String
        get() {
            var sec = prefs.getString("device_secret", null)
            if (sec.isNullOrBlank() || sec.length < 64) {
                val bytes = ByteArray(32)
                SecureRandom().nextBytes(bytes)
                sec = bytes.joinToString("") { "%02x".format(it) }
                prefs.edit().putString("device_secret", sec).apply()
            }
            return sec
        }

    fun rotateDeviceSecret(): String {
        val bytes = ByteArray(32)
        SecureRandom().nextBytes(bytes)
        val sec = bytes.joinToString("") { "%02x".format(it) }
        prefs.edit().putString("device_secret", sec).apply()
        return sec
    }

    val deviceName: String
        get() {
            val brand = Build.MANUFACTURER.orEmpty().trim()
            val model = Build.MODEL.orEmpty().trim()
            return if (model.startsWith(brand, ignoreCase = true)) model else "$brand $model".trim()
        }

    var appLanguage: AppLanguage
        get() = AppLanguage.fromCode(prefs.getString("app_language", AppLanguage.TR.code))
        set(value) = prefs.edit().putString("app_language", value.code).apply()

    var relayUrl: String
        get() = prefs.getString("relay_url", DEFAULT_RELAY_URL)?.trim()?.trimEnd('/') ?: DEFAULT_RELAY_URL
        set(value) = prefs.edit().putString("relay_url", value.trim().trimEnd('/')).apply()

    var permissionMode: PermissionMode
        get() = PermissionMode.fromWire(prefs.getString("permission_mode", PermissionMode.SEMI_AUTO.wireName))
        set(value) = prefs.edit().putString("permission_mode", value.wireName).apply()

    var privacyShieldEnabled: Boolean
        get() = prefs.getBoolean("privacy_shield", true)
        set(value) = prefs.edit().putBoolean("privacy_shield", value).apply()

    var remoteEnabled: Boolean
        get() = prefs.getBoolean("remote_enabled", true)
        set(value) = prefs.edit().putBoolean("remote_enabled", value).apply()

    var chatBubbleEnabled: Boolean
        get() = prefs.getBoolean("chat_bubble_enabled", true)
        set(value) = prefs.edit().putBoolean("chat_bubble_enabled", value).apply()

    var visualAppTapEnabled: Boolean
        get() = prefs.getBoolean("visual_app_tap_enabled", true)
        set(value) = prefs.edit().putBoolean("visual_app_tap_enabled", value).apply()

    var autoMcpTagEnabled: Boolean
        get() = prefs.getBoolean("auto_mcp_tag_enabled", true)
        set(value) = prefs.edit().putBoolean("auto_mcp_tag_enabled", value).apply()

    fun getProtectedPackages(): MutableSet<String> {
        val custom = prefs.getStringSet("custom_protected_pkgs", emptySet()) ?: emptySet()
        val removed = prefs.getStringSet("removed_protected_pkgs", emptySet()) ?: emptySet()
        val merged = DEFAULT_PROTECTED_PACKAGES.toMutableSet()
        merged.addAll(custom)
        merged.removeAll(removed)
        return merged
    }

    fun setPackageProtected(packageName: String, protected: Boolean) {
        val custom = (prefs.getStringSet("custom_protected_pkgs", emptySet()) ?: emptySet()).toMutableSet()
        val removed = (prefs.getStringSet("removed_protected_pkgs", emptySet()) ?: emptySet()).toMutableSet()
        if (protected) {
            custom.add(packageName)
            removed.remove(packageName)
        } else {
            custom.remove(packageName)
            if (DEFAULT_PROTECTED_PACKAGES.contains(packageName)) {
                removed.add(packageName)
            }
        }
        prefs.edit()
            .putStringSet("custom_protected_pkgs", custom)
            .putStringSet("removed_protected_pkgs", removed)
            .apply()
    }

    fun isProtectedApp(packageName: String?): Boolean {
        if (packageName.isNullOrBlank()) return false
        val pkg = packageName.lowercase()
        if (getProtectedPackages().contains(packageName)) return true
        return pkg.contains("bank") || pkg.contains("pay") || pkg.contains("wallet") ||
            pkg.contains("finans") || pkg.contains("borsa") || pkg.contains("edevlet")
    }

    fun isSystemSettingsApp(packageName: String?): Boolean {
        if (packageName.isNullOrBlank()) return false
        return SYSTEM_SETTINGS_PACKAGES.contains(packageName)
    }

    fun isDangerousLabel(label: String?): Boolean {
        if (label.isNullOrBlank()) return false
        val lower = label.lowercase()
        return SENSITIVE_KEYWORDS.any { lower.contains(it) }
    }

    private val tempAllowedPackages = HashMap<String, Long>()

    fun grantTempAllow(packageName: String, durationMs: Long = 5 * 60 * 1000L) {
        tempAllowedPackages[packageName] = System.currentTimeMillis() + durationMs
    }

    fun hasTempAllow(packageName: String?): Boolean {
        if (packageName.isNullOrBlank()) return false
        val expiry = tempAllowedPackages[packageName] ?: return false
        if (System.currentTimeMillis() > expiry) {
            tempAllowedPackages.remove(packageName)
            return false
        }
        return true
    }

    fun clearTempAllows() {
        tempAllowedPackages.clear()
    }
}
