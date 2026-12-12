package com.kreb.geminiphonemcp.net

import com.kreb.geminiphonemcp.security.SecurityConfig
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import org.json.JSONArray
import org.json.JSONObject
import java.util.concurrent.TimeUnit

class GeminiDirectAgent(private val config: SecurityConfig) {

    private val httpClient = OkHttpClient.Builder()
        .connectTimeout(20, TimeUnit.SECONDS)
        .readTimeout(50, TimeUnit.SECONDS)
        .writeTimeout(20, TimeUnit.SECONDS)
        .build()

    private val history = mutableListOf<JSONObject>()
    @Volatile
    private var cancelled = false

    fun cancel() {
        cancelled = true
    }

    fun clearHistory() {
        history.clear()
    }

    suspend fun runUserPrompt(
        userText: String,
        onStepStatus: (String) -> Unit,
        executeTool: suspend (cmd: String, args: JSONObject) -> JSONObject
    ): String {
        val apiKey = config.geminiApiKey
        if (apiKey.isBlank()) {
            return "Doğrudan balon içi kontrol için Gemini Phone MCP uygulamasından ücretsiz Google AI Studio API anahtarını eklemen gerekiyor (veya aşağıdan 'Gemini\\'de Aç' butonunu kullanabilirsin)."
        }

        cancelled = false
        val userTurn = JSONObject().apply {
            put("role", "user")
            put("parts", JSONArray().put(JSONObject().put("text", userText)))
        }
        history.add(userTurn)
        trimHistory()

        val maxTurns = 14
        for (step in 1..maxTurns) {
            if (cancelled) return "İşlem kullanıcı tarafından durduruldu."
            onStepStatus("Gemini düşünüyor...")

            val response = callGeminiApi(apiKey, config.geminiModel)
                ?: return "Gemini API yanıt vermedi. İnternet bağlantını ve API anahtarını kontrol et."

            if (response.has("error")) {
                val errMsg = response.optJSONObject("error")?.optString("message")
                    ?: response.optString("error")
                return "Gemini API Hatası: $errMsg"
            }

            val candidates = response.optJSONArray("candidates")
            if (candidates == null || candidates.length() == 0) {
                return "Gemini boş yanıt döndürdü."
            }

            val modelContent = candidates.getJSONObject(0).optJSONObject("content")
                ?: return "Gemini içerik döndürmedi."

            history.add(modelContent)
            trimHistory()

            val parts = modelContent.optJSONArray("parts") ?: JSONArray()
            val functionCalls = mutableListOf<JSONObject>()
            val textParts = StringBuilder()

            for (i in 0 until parts.length()) {
                val part = parts.getJSONObject(i)
                if (part.has("functionCall")) {
                    functionCalls.add(part.getJSONObject("functionCall"))
                } else if (part.has("text")) {
                    val t = part.optString("text")
                    if (t.isNotBlank()) {
                        if (textParts.isNotEmpty()) textParts.append("\n")
                        textParts.append(t)
                    }
                }
            }

            if (functionCalls.isEmpty()) {
                return textParts.toString().ifBlank { "İşlem tamamlandı." }
            }

            val responseParts = JSONArray()
            for (fc in functionCalls) {
                if (cancelled) return "İşlem kullanıcı tarafından durduruldu."
                val toolName = fc.optString("name")
                val toolArgs = fc.optJSONObject("args") ?: JSONObject()
                onStepStatus("Çalıştırılıyor: $toolName")
                val toolResult = try {
                    executeTool(toolName, toolArgs)
                } catch (e: Exception) {
                    JSONObject().put("ok", false).put("error", e.message ?: "Araç hatası")
                }
                responseParts.put(
                    JSONObject().put(
                        "functionResponse",
                        JSONObject().apply {
                            put("name", toolName)
                            put("response", JSONObject().put("result", toolResult))
                        }
                    )
                )
            }

            history.add(
                JSONObject().apply {
                    put("role", "user")
                    put("parts", responseParts)
                }
            )
            trimHistory()
        }

        return "Maksimum adım sayısına ulaşıldı. Devam etmemi istersen tekrar yaz."
    }

    private fun trimHistory() {
        while (history.size > 24) {
            history.removeAt(0)
        }
    }

    private suspend fun callGeminiApi(apiKey: String, model: String): JSONObject? = withContext(Dispatchers.IO) {
        try {
            val contents = JSONArray()
            for (turn in history) contents.put(turn)

            val payload = JSONObject().apply {
                put(
                    "systemInstruction",
                    JSONObject().put(
                        "parts",
                        JSONArray().put(
                            JSONObject().put(
                                "text",
                                "Sen kullanıcının Android telefonunu Gemini Phone MCP yüzen sohbet balonu üzerinden doğrudan kontrol eden asistansın. " +
                                    "Her zaman Türkçe, kısa ve net yanıt ver. Ekrandaki öğeleri görmek için get_screen_elements kullan, " +
                                    "koordinatlara göre tap/swipe/type_text uygula. Uygulama açarken open_app aracını visual_tap=true ile kullan. " +
                                    "Kullanıcı bir liste (ör. Spotify beğenilen şarkılar) istediğinde ilgili ekrana git, gerekirse aşağı kaydır ve gördüğün gerçek öğeleri listele."
                            )
                        )
                    )
                )
                put("contents", contents)
                put("tools", JSONArray().put(JSONObject().put("functionDeclarations", buildToolDeclarations())))
            }

            val url = "https://generativelanguage.googleapis.com/v1beta/models/$model:generateContent?key=$apiKey"
            val req = Request.Builder()
                .url(url)
                .post(payload.toString().toRequestBody("application/json; charset=utf-8".toMediaType()))
                .build()

            httpClient.newCall(req).execute().use { resp ->
                val body = resp.body?.string().orEmpty()
                if (body.isBlank()) return@withContext JSONObject().put("error", "HTTP ${resp.code}")
                JSONObject(body)
            }
        } catch (e: Exception) {
            JSONObject().put("error", e.message ?: "Ağ hatası")
        }
    }

    private fun buildToolDeclarations(): JSONArray {
        fun prop(type: String, desc: String): JSONObject =
            JSONObject().put("type", type).put("description", desc)

        fun tool(
            name: String,
            desc: String,
            props: Map<String, JSONObject> = emptyMap(),
            required: List<String> = emptyList()
        ): JSONObject {
            val propertiesObj = JSONObject()
            for ((k, v) in props) propertiesObj.put(k, v)
            val params = JSONObject()
                .put("type", "OBJECT")
                .put("properties", propertiesObj)
            if (required.isNotEmpty()) {
                val reqArr = JSONArray()
                required.forEach { reqArr.put(it) }
                params.put("required", reqArr)
            }
            return JSONObject()
                .put("name", name)
                .put("description", desc)
                .put("parameters", params)
        }

        return JSONArray().apply {
            put(tool("get_device_status", "Get screen size, foreground app package, permission mode, and privacy shield state."))
            put(
                tool(
                    "get_screen_elements",
                    "Read visible UI elements with text, content descriptions, bounds, and center [x, y] coordinates.",
                    mapOf("include_non_interactive" to prop("BOOLEAN", "Include static text labels. Default true."))
                )
            )
            put(
                tool(
                    "tap",
                    "Move the Gemini cursor smoothly to (x, y) and tap.",
                    mapOf(
                        "x" to prop("NUMBER", "Horizontal pixel X."),
                        "y" to prop("NUMBER", "Vertical pixel Y."),
                        "label" to prop("STRING", "Short description of target.")
                    ),
                    listOf("x", "y")
                )
            )
            put(
                tool(
                    "long_press",
                    "Move cursor to (x, y) and long press.",
                    mapOf(
                        "x" to prop("NUMBER", "X coordinate."),
                        "y" to prop("NUMBER", "Y coordinate."),
                        "duration_ms" to prop("NUMBER", "Duration in ms."),
                        "label" to prop("STRING", "Short label.")
                    ),
                    listOf("x", "y")
                )
            )
            put(
                tool(
                    "swipe",
                    "Swipe/scroll from (x1, y1) to (x2, y2).",
                    mapOf(
                        "x1" to prop("NUMBER", "Start X."),
                        "y1" to prop("NUMBER", "Start Y."),
                        "x2" to prop("NUMBER", "End X."),
                        "y2" to prop("NUMBER", "End Y."),
                        "duration_ms" to prop("NUMBER", "Duration in ms."),
                        "label" to prop("STRING", "Short label.")
                    ),
                    listOf("x1", "y1", "x2", "y2")
                )
            )
            put(
                tool(
                    "type_text",
                    "Enter Unicode text into the focused field or tap (x, y) first.",
                    mapOf(
                        "text" to prop("STRING", "Text to type."),
                        "x" to prop("NUMBER", "Optional X coordinate."),
                        "y" to prop("NUMBER", "Optional Y coordinate."),
                        "clear_first" to prop("BOOLEAN", "Replace existing text."),
                        "submit" to prop("BOOLEAN", "Press enter after typing."),
                        "label" to prop("STRING", "Short label.")
                    ),
                    listOf("text")
                )
            )
            put(
                tool(
                    "press_system_key",
                    "Press Android system key: back, home, recents, notifications, or quick_settings.",
                    mapOf("key" to prop("STRING", "One of: back, home, recents, notifications, quick_settings.")),
                    listOf("key")
                )
            )
            put(
                tool(
                    "open_app",
                    "Open an app by name or package. When visual_tap is true, taps the icon visibly on the home screen if found.",
                    mapOf(
                        "query" to prop("STRING", "App name or package name."),
                        "visual_tap" to prop("BOOLEAN", "Visibly move cursor and tap icon on home screen when found. Default true.")
                    ),
                    listOf("query")
                )
            )
            put(
                tool(
                    "wait_seconds",
                    "Wait 1 to 5 seconds and optionally return updated screen elements.",
                    mapOf(
                        "seconds" to prop("NUMBER", "Seconds (1-5)."),
                        "return_screen" to prop("BOOLEAN", "Return fresh UI tree after waiting.")
                    ),
                    listOf("seconds")
                )
            )
        }
    }
}
