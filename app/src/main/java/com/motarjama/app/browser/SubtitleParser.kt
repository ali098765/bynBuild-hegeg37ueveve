package com.motarjama.app.browser

import android.text.Html
import org.json.JSONArray
import org.json.JSONObject

data class SubtitleCue(
    val startMs: Long,
    val endMs: Long,
    val text: String
)

object SubtitleParser {
    private val TIMESTAMP_REGEX = Regex(
        """(\d{1,2}:)?(\d{2}):(\d{2})[.,](\d{3})\s*-->\s*(\d{1,2}:)?(\d{2}):(\d{2})[.,](\d{3})"""
    )
    private val YT_XML_TEXT_REGEX = Regex(
        """<text\b[^>]*start="([\d.]+)"[^>]*dur="([\d.]+)"[^>]*>(.*?)</text>""",
        setOf(RegexOption.DOT_MATCHES_ALL)
    )
    private val YT_XML_P_REGEX = Regex(
        """<p\b[^>]*\bt="(\d+)"[^>]*\bd="(\d+)"[^>]*>(.*?)</p>""",
        setOf(RegexOption.DOT_MATCHES_ALL)
    )

    /**
     * Auto-detects subtitle format: YouTube JSON3, YouTube XML (`timedtext`), WebVTT, or SRT.
     */
    fun parseAnySubtitle(raw: String): List<SubtitleCue> {
        val trimmed = raw.trim()
        if (trimmed.isEmpty()) return emptyList()
        return when {
            trimmed.startsWith("{") && trimmed.contains("\"events\"") -> parseYouTubeJson3(trimmed)
            trimmed.startsWith("<") -> parseYouTubeXml(trimmed)
            else -> parseVttOrSrt(trimmed)
        }
    }

    /** Parses YouTube `/api/timedtext?fmt=json3` responses. */
    fun parseYouTubeJson3(raw: String): List<SubtitleCue> {
        val root = try {
            JSONObject(raw)
        } catch (_: Exception) {
            return emptyList()
        }
        val events = root.optJSONArray("events") ?: return emptyList()
        val cues = ArrayList<SubtitleCue>(events.length())
        for (i in 0 until events.length()) {
            val ev = events.optJSONObject(i) ?: continue
            val startMs = ev.optLong("tStartMs", -1L)
            val durMs = ev.optLong("dDurationMs", 0L)
            val segs = ev.optJSONArray("segs") ?: continue
            if (startMs < 0L) continue

            val sb = StringBuilder()
            for (j in 0 until segs.length()) {
                val segText = segs.optJSONObject(j)?.optString("utf8").orEmpty()
                if (segText.isNotEmpty()) sb.append(segText)
            }
            val cleaned = sb.toString().replace("\n", " ").replace(Regex("\\s+"), " ").trim()
            if (cleaned.isNotEmpty()) {
                val endMs = if (durMs > 0L) startMs + durMs else startMs + 2500L
                cues.add(SubtitleCue(startMs, endMs, cleaned))
            }
        }
        return cues.sortedBy { it.startMs }
    }

    /** Parses YouTube `/api/timedtext` XML (`<text>` or `<p>` / srv3) responses. */
    fun parseYouTubeXml(raw: String): List<SubtitleCue> {
        val cues = ArrayList<SubtitleCue>()
        YT_XML_TEXT_REGEX.findAll(raw).forEach { match ->
            val startSec = match.groupValues[1].toDoubleOrNull() ?: return@forEach
            val durSec = match.groupValues[2].toDoubleOrNull() ?: 2.0
            val text = decodeXmlEntities(match.groupValues[3])
            if (text.isNotEmpty()) {
                val startMs = (startSec * 1000.0).toLong()
                val endMs = startMs + (durSec * 1000.0).toLong().coerceAtLeast(500L)
                cues.add(SubtitleCue(startMs, endMs, text))
            }
        }
        if (cues.isNotEmpty()) return cues.sortedBy { it.startMs }

        YT_XML_P_REGEX.findAll(raw).forEach { match ->
            val startMs = match.groupValues[1].toLongOrNull() ?: return@forEach
            val durMs = match.groupValues[2].toLongOrNull() ?: 2000L
            val text = decodeXmlEntities(match.groupValues[3])
            if (text.isNotEmpty()) {
                cues.add(SubtitleCue(startMs, startMs + durMs.coerceAtLeast(500L), text))
            }
        }
        return cues.sortedBy { it.startMs }
    }

    /** Parses WebVTT (.vtt) or SubRip (.srt) text into timestamped [SubtitleCue] items. */
    fun parseVttOrSrt(raw: String): List<SubtitleCue> {
        if (raw.isBlank()) return emptyList()
        val lines = raw.replace("\r\n", "\n").replace('\r', '\n').split("\n")
        val cues = ArrayList<SubtitleCue>()
        var i = 0
        while (i < lines.size) {
            val line = lines[i].trim()
            val match = TIMESTAMP_REGEX.find(line)
            if (match != null) {
                val startMs = parseTimestampMs(
                    match.groupValues[1],
                    match.groupValues[2],
                    match.groupValues[3],
                    match.groupValues[4]
                )
                val endMs = parseTimestampMs(
                    match.groupValues[5],
                    match.groupValues[6],
                    match.groupValues[7],
                    match.groupValues[8]
                )
                i++
                val textBuilder = StringBuilder()
                while (i < lines.size && lines[i].trim().isNotEmpty()) {
                    val cleaned = lines[i]
                        .replace(Regex("<[^>]+>"), "")
                        .trim()
                    if (cleaned.isNotEmpty()) {
                        if (textBuilder.isNotEmpty()) textBuilder.append(' ')
                        textBuilder.append(cleaned)
                    }
                    i++
                }
                val text = textBuilder.toString().trim()
                if (text.isNotEmpty() && endMs > startMs) {
                    cues.add(SubtitleCue(startMs, endMs, text))
                }
            } else {
                i++
            }
        }
        return cues.sortedBy { it.startMs }
    }

    /** Parses Gemini JSON array response `[{"start": 1.2, "end": 4.0, "text": "..."}]` offset by [baseOffsetMs]. */
    fun parseGeminiTimedJson(rawResponse: String, baseOffsetMs: Long): List<SubtitleCue> {
        val startIdx = rawResponse.indexOf('[')
        val endIdx = rawResponse.lastIndexOf(']')
        if (startIdx == -1 || endIdx <= startIdx) return emptyList()

        val jsonSlice = rawResponse.substring(startIdx, endIdx + 1)
        val array = try {
            JSONArray(jsonSlice)
        } catch (_: Exception) {
            return emptyList()
        }

        val cues = ArrayList<SubtitleCue>(array.length())
        for (i in 0 until array.length()) {
            val obj = array.optJSONObject(i) ?: continue
            val startSec = obj.optDouble("start", -1.0)
            val endSec = obj.optDouble("end", -1.0)
            val text = obj.optString("text", "").trim()
            if (startSec >= 0.0 && endSec > startSec && text.isNotEmpty()) {
                cues.add(
                    SubtitleCue(
                        startMs = baseOffsetMs + (startSec * 1000.0).toLong(),
                        endMs = baseOffsetMs + (endSec * 1000.0).toLong(),
                        text = text
                    )
                )
            }
        }
        return cues.sortedBy { it.startMs }
    }

    private fun decodeXmlEntities(raw: String): String {
        val stripped = raw.replace(Regex("<[^>]+>"), "")
        return try {
            Html.fromHtml(stripped, Html.FROM_HTML_MODE_LEGACY).toString()
                .replace("\n", " ")
                .replace(Regex("\\s+"), " ")
                .trim()
        } catch (_: Exception) {
            stripped
                .replace("&amp;", "&")
                .replace("&lt;", "<")
                .replace("&gt;", ">")
                .replace("&quot;", "\"")
                .replace("&#39;", "'")
                .replace("\n", " ")
                .replace(Regex("\\s+"), " ")
                .trim()
        }
    }

    private fun parseTimestampMs(
        hoursPart: String,
        minutesPart: String,
        secondsPart: String,
        millisPart: String
    ): Long {
        val hours = hoursPart.trimEnd(':').toLongOrNull() ?: 0L
        val minutes = minutesPart.toLongOrNull() ?: 0L
        val seconds = secondsPart.toLongOrNull() ?: 0L
        val millis = millisPart.toLongOrNull() ?: 0L
        return (hours * 3600_000L) + (minutes * 60_000L) + (seconds * 1000L) + millis
    }
}
