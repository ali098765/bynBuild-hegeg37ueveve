package com.motarjama.app.browser

import android.util.Base64
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import org.json.JSONArray
import org.json.JSONObject
import java.net.URLEncoder
import java.nio.charset.StandardCharsets
import java.util.concurrent.TimeUnit

data class TranslationResult(
    val cues: List<SubtitleCue>,
    val errorMessage: String? = null
)

/**
 * Translates either pre-existing VTT/SRT/YouTube timedtext subtitle cues or lookahead
 * audio/video chunks into timestamped simplified Modern Standard Arabic (Netflix style)
 * using the user's existing Gemini API key.
 */
class GeminiSubtitleTranslator(
    private val client: OkHttpClient = OkHttpClient.Builder()
        .connectTimeout(15, TimeUnit.SECONDS)
        .readTimeout(45, TimeUnit.SECONDS)
        .writeTimeout(45, TimeUnit.SECONDS)
        .build()
) {
    /**
     * Translates a batch of existing [SubtitleCue] items while preserving their exact
     * millisecond `startMs` and `endMs` timestamps.
     */
    suspend fun translateCues(
        apiKey: String,
        cues: List<SubtitleCue>
    ): TranslationResult = withContext(Dispatchers.IO) {
        if (apiKey.isBlank()) {
            return@withContext TranslationResult(emptyList(), "أضف مفتاح Gemini API أولاً")
        }
        if (cues.isEmpty()) {
            return@withContext TranslationResult(emptyList(), "ملف الترجمة فارغ")
        }

        val result = ArrayList<SubtitleCue>(cues.size)
        val batchSize = 40
        var lastError: String? = null
        for (batch in cues.chunked(batchSize)) {
            val payload = JSONArray()
            batch.forEachIndexed { idx, cue ->
                payload.put(
                    JSONObject()
                        .put("i", idx)
                        .put("t", cue.text)
                )
            }

            val prompt = """
                Translate each subtitle item below into simplified Modern Standard Arabic (الفصحى المبسّطة، أسلوب Netflix).
                Strictly forbid Egyptian or any other regional dialect. Keep wording concise and natural for 2-line movie subtitles.
                Return ONLY a valid JSON array of objects with exact fields {"i": <number>, "t": "<Arabic translation>"} matching the input indices.
                Input:
                $payload
            """.trimIndent()

            val apiResp = callGeminiGenerateContent(
                apiKey = apiKey,
                parts = JSONArray().put(JSONObject().put("text", prompt))
            )
            if (apiResp.errorMessage != null) {
                lastError = apiResp.errorMessage
                break
            }

            val mapped = parseIndexedTranslations(apiResp.text)
            batch.forEachIndexed { idx, cue ->
                val translated = mapped[idx]
                if (!translated.isNullOrBlank()) {
                    result.add(cue.copy(text = translated))
                } else {
                    result.add(cue)
                }
            }
        }
        TranslationResult(result, if (result.isEmpty()) lastError else null)
    }

    /**
     * Sends a downloaded video/audio segment (e.g. HLS `.ts`) to Gemini and returns
     * timestamped Arabic subtitle cues offset by [chunkStartMs].
     */
    suspend fun translateMediaChunk(
        apiKey: String,
        mediaBytes: ByteArray,
        mimeType: String,
        chunkStartMs: Long
    ): TranslationResult = withContext(Dispatchers.IO) {
        if (apiKey.isBlank()) {
            return@withContext TranslationResult(emptyList(), "أضف مفتاح Gemini API أولاً")
        }
        if (mediaBytes.isEmpty()) {
            return@withContext TranslationResult(emptyList(), "المقطع الصوتي فارغ")
        }

        val base64Data = Base64.encodeToString(mediaBytes, Base64.NO_WRAP)
        val prompt = """
            Listen to this audio/video segment and translate all spoken dialogue into simplified Modern Standard Arabic (الفصحى المبسّطة، أسلوب Netflix).
            Strictly forbid Egyptian or any other regional dialect. Ignore music and silence.
            Return ONLY a valid JSON array of objects with exact timestamps in seconds relative to the START of this clip:
            [{"start": 0.5, "end": 3.2, "text": "الترجمة هنا"}]
            If there is no speech in this clip, return [].
        """.trimIndent()

        val parts = JSONArray()
            .put(JSONObject().put("text", prompt))
            .put(
                JSONObject().put(
                    "inlineData",
                    JSONObject()
                        .put("mimeType", mimeType)
                        .put("data", base64Data)
                )
            )

        val apiResp = callGeminiGenerateContent(apiKey = apiKey, parts = parts)
        if (apiResp.errorMessage != null) {
            return@withContext TranslationResult(emptyList(), apiResp.errorMessage)
        }
        val cues = SubtitleParser.parseGeminiTimedJson(apiResp.text, chunkStartMs)
        TranslationResult(cues, null)
    }

    private data class ApiCallResult(val text: String, val errorMessage: String?)

    private fun callGeminiGenerateContent(apiKey: String, parts: JSONArray): ApiCallResult {
        var lastError: String? = null
        for (modelId in TRANSLATE_MODELS) {
            val attempt = callGeminiWithModel(apiKey, modelId, parts)
            if (attempt.errorMessage == null) {
                return attempt
            }
            lastError = "$modelId → ${attempt.errorMessage}"
            // Only fall back when the model endpoint is unavailable/not found.
            if (!attempt.errorMessage.startsWith("HTTP 404") &&
                !attempt.errorMessage.startsWith("HTTP 400") &&
                !attempt.errorMessage.startsWith("HTTP 429")
            ) {
                return ApiCallResult("", lastError)
            }
        }
        return ApiCallResult("", lastError ?: "تعذّر الاتصال بنموذج Gemini")
    }

    private fun callGeminiWithModel(apiKey: String, modelId: String, parts: JSONArray): ApiCallResult {
        val encodedKey = URLEncoder.encode(apiKey.trim(), StandardCharsets.UTF_8.name())
        val url = "$BASE_URL/models/$modelId:generateContent?key=$encodedKey"

        val bodyJson = JSONObject()
            .put(
                "contents",
                JSONArray().put(
                    JSONObject()
                        .put("role", "user")
                        .put("parts", parts)
                )
            )
            .put(
                "generationConfig",
                JSONObject()
                    .put("temperature", 0.2)
                    .put("responseMimeType", "application/json")
            )

        val request = Request.Builder()
            .url(url)
            .post(bodyJson.toString().toRequestBody(JSON_MEDIA_TYPE))
            .build()

        return try {
            client.newCall(request).execute().use { response ->
                val raw = response.body?.string().orEmpty()
                if (!response.isSuccessful) {
                    val serverMsg = try {
                        JSONObject(raw).optJSONObject("error")?.optString("message").orEmpty()
                    } catch (_: Exception) {
                        ""
                    }
                    val detail = if (serverMsg.isNotBlank()) "HTTP ${response.code}: $serverMsg" else "HTTP ${response.code}"
                    return ApiCallResult("", detail)
                }
                ApiCallResult(extractCandidateText(raw), null)
            }
        } catch (e: Exception) {
            ApiCallResult("", e.localizedMessage ?: "خطأ اتصال بـ Gemini")
        }
    }

    private fun extractCandidateText(rawJson: String): String {
        return try {
            val root = JSONObject(rawJson)
            val candidates = root.optJSONArray("candidates") ?: return ""
            val content = candidates.optJSONObject(0)?.optJSONObject("content") ?: return ""
            val parts = content.optJSONArray("parts") ?: return ""
            val sb = StringBuilder()
            for (i in 0 until parts.length()) {
                val text = parts.optJSONObject(i)?.optString("text").orEmpty()
                if (text.isNotEmpty()) sb.append(text)
            }
            sb.toString()
        } catch (_: Exception) {
            ""
        }
    }

    private fun parseIndexedTranslations(rawResponse: String): Map<Int, String> {
        val startIdx = rawResponse.indexOf('[')
        val endIdx = rawResponse.lastIndexOf(']')
        if (startIdx == -1 || endIdx <= startIdx) return emptyMap()
        return try {
            val arr = JSONArray(rawResponse.substring(startIdx, endIdx + 1))
            val map = HashMap<Int, String>(arr.length())
            for (i in 0 until arr.length()) {
                val obj = arr.optJSONObject(i) ?: continue
                if (obj.has("i") && obj.has("t")) {
                    map[obj.getInt("i")] = obj.optString("t").trim()
                }
            }
            map
        } catch (_: Exception) {
            emptyMap()
        }
    }

    companion object {
        private const val BASE_URL = "https://generativelanguage.googleapis.com/v1beta"
        private val TRANSLATE_MODELS = listOf("gemini-3.5-flash-lite", "gemini-3.6-flash", "gemini-3.8-flash")
        private val JSON_MEDIA_TYPE = "application/json; charset=utf-8".toMediaType()
    }
}
