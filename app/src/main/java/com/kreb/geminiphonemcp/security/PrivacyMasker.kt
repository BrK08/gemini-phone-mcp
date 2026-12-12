package com.kreb.geminiphonemcp.security

import android.text.InputType
import android.view.accessibility.AccessibilityNodeInfo

object PrivacyMasker {

    private val IBAN_REGEX = Regex("""\bTR\s*(?:\d\s*){24}\b""", RegexOption.IGNORE_CASE)
    private val CARD_CANDIDATE_REGEX = Regex("""\b(?:\d[ -]?){15,19}\b""")
    private val ELEVEN_DIGIT_REGEX = Regex("""\b[1-9]\d{10}\b""")
    private val OTP_CONTEXT_REGEX = Regex(
        """(doğrulama|dogrulama|kod|şifre|sifre|onay|otp|code|pin|sms|tek kullanımlık|verification)""",
        RegexOption.IGNORE_CASE
    )
    private val OTP_DIGITS_REGEX = Regex("""\b\d{4,8}\b""")
    private val CVV_REGEX = Regex("""(?i)(cvv|cvc|güvenlik kodu|guvenlik kodu)\s*[:\-]?\s*\d{3,4}\b""")

    fun isPasswordNode(node: AccessibilityNodeInfo): Boolean {
        if (node.isPassword) return true
        val inputType = node.inputType
        val variation = inputType and InputType.TYPE_MASK_VARIATION
        val cls = inputType and InputType.TYPE_MASK_CLASS
        if (cls == InputType.TYPE_CLASS_TEXT) {
            if (variation == InputType.TYPE_TEXT_VARIATION_PASSWORD ||
                variation == InputType.TYPE_TEXT_VARIATION_WEB_PASSWORD ||
                variation == InputType.TYPE_TEXT_VARIATION_VISIBLE_PASSWORD
            ) {
                return true
            }
        }
        if (cls == InputType.TYPE_CLASS_NUMBER && variation == InputType.TYPE_NUMBER_VARIATION_PASSWORD) {
            return true
        }
        val viewId = node.viewIdResourceName?.lowercase().orEmpty()
        if (viewId.contains("password") || viewId.contains("passwd") || viewId.contains("sifre") || viewId.contains("pin_input")) {
            return true
        }
        return false
    }

    fun sanitizeNodeText(node: AccessibilityNodeInfo, rawText: String?, shieldEnabled: Boolean): String {
        if (rawText.isNullOrBlank()) return ""
        if (!shieldEnabled) return rawText
        if (isPasswordNode(node)) return "[GIZLI_SIFRE]"
        return sanitizeText(rawText, true)
    }

    fun sanitizeText(input: String?, shieldEnabled: Boolean): String {
        if (input.isNullOrBlank() || !shieldEnabled) return input.orEmpty()
        var out = input

        out = IBAN_REGEX.replace(out, "[IBAN_GIZLENDI]")

        out = CVV_REGEX.replace(out) { m -> "${m.groupValues[1]}: [CVV_GIZLENDI]" }

        out = CARD_CANDIDATE_REGEX.replace(out) { match ->
            val digits = match.value.filter { it.isDigit() }
            if (digits.length in 15..19 && passesLuhn(digits)) {
                "[KART_NO_GIZLENDI]"
            } else {
                match.value
            }
        }

        out = ELEVEN_DIGIT_REGEX.replace(out) { match ->
            if (isValidTckn(match.value)) "[TCKN_GIZLENDI]" else match.value
        }

        if (OTP_CONTEXT_REGEX.containsMatchIn(out)) {
            out = OTP_DIGITS_REGEX.replace(out, "[OTP_GIZLENDI]")
        }

        return out
    }

    private fun passesLuhn(digits: String): Boolean {
        var sum = 0
        var doubleDigit = false
        for (i in digits.length - 1 downTo 0) {
            var d = digits[i] - '0'
            if (doubleDigit) {
                d *= 2
                if (d > 9) d -= 9
            }
            sum += d
            doubleDigit = !doubleDigit
        }
        return sum % 10 == 0
    }

    private fun isValidTckn(tckn: String): Boolean {
        if (tckn.length != 11 || tckn[0] == '0') return false
        val d = IntArray(11) { tckn[it] - '0' }
        val oddSum = d[0] + d[2] + d[4] + d[6] + d[8]
        val evenSum = d[1] + d[3] + d[5] + d[7]
        val check10 = ((oddSum * 7) - evenSum).mod(10)
        if (check10 != d[9]) return false
        val sum10 = (0..9).sumOf { d[it] }
        return (sum10 % 10) == d[10]
    }
}
