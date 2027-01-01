package com.motarjama.app.browser

import android.content.Context
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import okhttp3.OkHttpClient
import okhttp3.Request
import java.io.ByteArrayOutputStream
import java.net.URI
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.TimeUnit

data class BrowserSyncState(
    val modeLabel: String = "تصفّح آمن بدون إعلانات",
    val activeSubtitle: String = "",
    val hasDetectedSubtitles: Boolean = false,
    val hasDetectedMedia: Boolean = false,
    val isTranslating: Boolean = false,
    val shouldPauseForInitialLoad: Boolean = false,
    val errorText: String? = null,
    val readyChunks: Int = 0
)

/**
 * Rolling double-buffered lookahead subtitle coordinator for both the built-in browser
 * and the internal video player.
 *
 * 1. Fast path (`.vtt`, `.srt`, YouTube `/api/timedtext`): downloads and translates the full
 *    timed subtitle track once for exact 0 ms sync.
 * 2. HLS lookahead path (`.m3u8`): downloads and translates rolling 45-second `.ts` chunks.
 * 3. MP4 lookahead path (`.mp4` with no subtitles): extracts rolling 45-second audio-only
 *    chunks via [Mp4AudioChunkExtractor] (when [appContext] is provided) and translates them
 *    with exact timestamps before playback begins, silently prefetching chunk N+1!
 */
class LookaheadSubtitleManager(
    private val scope: CoroutineScope,
    private val apiKeyProvider: () -> String,
    private val appContext: Context? = null,
    private val translator: GeminiSubtitleTranslator = GeminiSubtitleTranslator()
) {
    private val httpClient = OkHttpClient.Builder()
        .connectTimeout(12, TimeUnit.SECONDS)
        .readTimeout(20, TimeUnit.SECONDS)
        .followRedirects(true)
        .build()

    private val _state = MutableStateFlow(BrowserSyncState())
    val state: StateFlow<BrowserSyncState> = _state.asStateFlow()

    @Volatile
    private var fullSubtitleCues: List<SubtitleCue> = emptyList()

    @Volatile
    private var processedSubtitleUrl: String? = null

    @Volatile
    private var activePlaylistUrl: String? = null

    @Volatile
    private var activeMp4Url: String? = null

    @Volatile
    private var hlsSegments: List<HlsSegment> = emptyList()

    private val chunkCache = ConcurrentHashMap<Int, List<SubtitleCue>>()
    private val inFlightChunks = ConcurrentHashMap.newKeySet<Int>()

    private var subtitleJob: Job? = null
    private var playlistJob: Job? = null

    fun resetForNewPage() {
        subtitleJob?.cancel()
        playlistJob?.cancel()
        fullSubtitleCues = emptyList()
        processedSubtitleUrl = null
        activePlaylistUrl = null
        activeMp4Url = null
        hlsSegments = emptyList()
        chunkCache.clear()
        inFlightChunks.clear()
        _state.value = BrowserSyncState()
    }

    fun onPossibleSubtitleUrl(url: String) {
        val clean = url.lowercase()
        val isYouTubeTimedText = clean.contains("/api/timedtext")
        val isSubtitle = clean.contains(".vtt") || clean.contains(".srt") || isYouTubeTimedText
        if (!isSubtitle || url == processedSubtitleUrl) return

        val apiKey = apiKeyProvider().trim()
        if (apiKey.isBlank()) {
            _state.value = _state.value.copy(
                hasDetectedSubtitles = true,
                shouldPauseForInitialLoad = false,
                errorText = "أضف مفتاح Gemini API للترجمة",
                modeLabel = "أضف مفتاح Gemini API للترجمة"
            )
            return
        }

        processedSubtitleUrl = url
        subtitleJob?.cancel()
        subtitleJob = scope.launch(Dispatchers.IO) {
            _state.value = _state.value.copy(
                hasDetectedSubtitles = true,
                isTranslating = true,
                shouldPauseForInitialLoad = true,
                errorText = null,
                modeLabel = "جاري تجهيز الترجمة للبدء بتزامن 0 ms..."
            )
            val fetchUrl = if (isYouTubeTimedText && !clean.contains("fmt=")) {
                if (url.contains("?")) "$url&fmt=json3" else "$url?fmt=json3"
            } else {
                url
            }
            val raw = downloadText(fetchUrl)
            if (raw.isBlank()) {
                _state.value = _state.value.copy(
                    isTranslating = false,
                    shouldPauseForInitialLoad = false,
                    errorText = "تعذّر قراءة ملف الترجمة من الموقع",
                    modeLabel = "تعذّر قراءة ملف الترجمة"
                )
                return@launch
            }
            val parsed = SubtitleParser.parseAnySubtitle(raw)
            if (parsed.isEmpty()) {
                _state.value = _state.value.copy(
                    isTranslating = false,
                    shouldPauseForInitialLoad = false,
                    errorText = "ملف الترجمة فارغ",
                    modeLabel = "ملف الترجمة فارغ"
                )
                return@launch
            }
            val result = translator.translateCues(apiKey, parsed)
            if (result.cues.isNotEmpty()) {
                fullSubtitleCues = result.cues
                _state.value = _state.value.copy(
                    isTranslating = false,
                    shouldPauseForInitialLoad = false,
                    errorText = null,
                    modeLabel = "تزامن 0 ms نشط (ترجمة جاهزة)"
                )
            } else {
                val err = result.errorMessage ?: "تعذّر الاتصال بـ Gemini"
                _state.value = _state.value.copy(
                    isTranslating = false,
                    shouldPauseForInitialLoad = false,
                    errorText = err,
                    modeLabel = err
                )
            }
        }
    }

    fun onPossibleMediaUrl(url: String) {
        val lower = url.lowercase()
        val isHls = lower.contains(".m3u8")
        val isMp4 = lower.contains(".mp4")
        if (!isHls && !isMp4) return

        if (!_state.value.hasDetectedMedia) {
            _state.value = _state.value.copy(hasDetectedMedia = true)
        }

        if (isHls && url != activePlaylistUrl && fullSubtitleCues.isEmpty()) {
            activePlaylistUrl = url
            activeMp4Url = null
            playlistJob?.cancel()
            playlistJob = scope.launch(Dispatchers.IO) {
                val parsed = parseHlsPlaylist(url)
                if (parsed.isNotEmpty()) {
                    hlsSegments = parsed
                    _state.value = _state.value.copy(
                        hasDetectedMedia = true,
                        isTranslating = true,
                        shouldPauseForInitialLoad = true,
                        errorText = null,
                        modeLabel = "جاري تجهيز الدفعة الأولى (تزامن 0 ms)..."
                    )
                    ensureHlsChunkQueued(0, pauseUntilReady = true)
                }
            }
        } else if (isMp4 && url != activeMp4Url && activePlaylistUrl == null && fullSubtitleCues.isEmpty()) {
            activeMp4Url = url
            if (appContext != null) {
                _state.value = _state.value.copy(
                    hasDetectedMedia = true,
                    isTranslating = true,
                    shouldPauseForInitialLoad = true,
                    errorText = null,
                    modeLabel = "جاري استخراج صوت الدفعة الأولى..."
                )
                ensureMp4ChunkQueued(0, pauseUntilReady = true)
            }
        }
    }

    /**
     * Called periodically (~120–150 ms) with the active video playback position.
     */
    fun onVideoPositionMs(positionMs: Long) {
        val full = fullSubtitleCues
        if (full.isNotEmpty()) {
            val active = findActiveCue(full, positionMs)
            if (active != _state.value.activeSubtitle) {
                _state.value = _state.value.copy(activeSubtitle = active)
            }
            return
        }

        val chunkIndex = (positionMs / CHUNK_DURATION_MS).toInt().coerceAtLeast(0)

        if (hlsSegments.isNotEmpty()) {
            ensureHlsChunkQueued(chunkIndex, pauseUntilReady = !chunkCache.containsKey(chunkIndex))
            ensureHlsChunkQueued(chunkIndex + 1, pauseUntilReady = false)
            val active = findActiveCue(chunkCache[chunkIndex].orEmpty(), positionMs)
            if (active != _state.value.activeSubtitle) {
                _state.value = _state.value.copy(activeSubtitle = active)
            }
            return
        }

        if (activeMp4Url != null && appContext != null) {
            ensureMp4ChunkQueued(chunkIndex, pauseUntilReady = !chunkCache.containsKey(chunkIndex))
            ensureMp4ChunkQueued(chunkIndex + 1, pauseUntilReady = false)
            val active = findActiveCue(chunkCache[chunkIndex].orEmpty(), positionMs)
            if (active != _state.value.activeSubtitle) {
                _state.value = _state.value.copy(activeSubtitle = active)
            }
        }
    }

    private fun ensureMp4ChunkQueued(chunkIndex: Int, pauseUntilReady: Boolean) {
        val ctx = appContext ?: return
        val mp4Url = activeMp4Url ?: return
        if (chunkCache.containsKey(chunkIndex) || !inFlightChunks.add(chunkIndex)) return

        val apiKey = apiKeyProvider().trim()
        if (apiKey.isBlank()) {
            inFlightChunks.remove(chunkIndex)
            _state.value = _state.value.copy(
                isTranslating = false,
                shouldPauseForInitialLoad = false,
                errorText = "أضف مفتاح Gemini API للترجمة",
                modeLabel = "أضف مفتاح Gemini API للترجمة"
            )
            return
        }

        val chunkStartMs = chunkIndex * CHUNK_DURATION_MS
        scope.launch(Dispatchers.IO) {
            try {
                _state.value = _state.value.copy(
                    isTranslating = true,
                    shouldPauseForInitialLoad = pauseUntilReady || _state.value.shouldPauseForInitialLoad,
                    errorText = null,
                    modeLabel = "جاري استخراج صوت الدفعة ${chunkIndex + 1}..."
                )
                val extractResult = Mp4AudioChunkExtractor.extractChunk(
                    context = ctx,
                    mp4Url = mp4Url,
                    startMs = chunkStartMs,
                    durationMs = CHUNK_DURATION_MS
                )
                val chunk = extractResult.getOrElse { err ->
                    _state.value = _state.value.copy(
                        isTranslating = inFlightChunks.size > 1,
                        shouldPauseForInitialLoad = false,
                        errorText = err.localizedMessage ?: "تعذّر استخراج صوت MP4",
                        modeLabel = err.localizedMessage ?: "تعذّر استخراج صوت MP4"
                    )
                    return@launch
                }

                _state.value = _state.value.copy(
                    isTranslating = true,
                    modeLabel = "جاري ترجمة الدفعة ${chunkIndex + 1} عبر Gemini..."
                )

                val result = translator.translateMediaChunk(
                    apiKey = apiKey,
                    mediaBytes = chunk.bytes,
                    mimeType = chunk.mimeType,
                    chunkStartMs = chunk.actualStartMs
                )
                if (result.errorMessage != null) {
                    _state.value = _state.value.copy(
                        isTranslating = inFlightChunks.size > 1,
                        shouldPauseForInitialLoad = false,
                        errorText = result.errorMessage,
                        modeLabel = result.errorMessage
                    )
                } else {
                    chunkCache[chunkIndex] = result.cues
                    _state.value = _state.value.copy(
                        isTranslating = inFlightChunks.size > 1,
                        shouldPauseForInitialLoad = false,
                        errorText = null,
                        readyChunks = chunkCache.size,
                        modeLabel = "تزامن 0 ms نشط • دفعات جاهزة: ${chunkCache.size}"
                    )
                }
            } catch (e: Exception) {
                _state.value = _state.value.copy(
                    isTranslating = inFlightChunks.size > 1,
                    shouldPauseForInitialLoad = false,
                    errorText = e.localizedMessage ?: "خطأ في ترجمة MP4",
                    modeLabel = "خطأ في ترجمة MP4"
                )
            } finally {
                inFlightChunks.remove(chunkIndex)
            }
        }
    }

    private fun ensureHlsChunkQueued(chunkIndex: Int, pauseUntilReady: Boolean) {
        if (chunkCache.containsKey(chunkIndex) || !inFlightChunks.add(chunkIndex)) return
        val apiKey = apiKeyProvider().trim()
        if (apiKey.isBlank()) {
            inFlightChunks.remove(chunkIndex)
            _state.value = _state.value.copy(
                isTranslating = false,
                shouldPauseForInitialLoad = false,
                errorText = "أضف مفتاح Gemini API للترجمة",
                modeLabel = "أضف مفتاح Gemini API للترجمة"
            )
            return
        }

        val chunkStartMs = chunkIndex * CHUNK_DURATION_MS
        val chunkEndMs = chunkStartMs + CHUNK_DURATION_MS
        val segments = hlsSegments.filter { seg ->
            seg.endMs > chunkStartMs && seg.startMs < chunkEndMs
        }
        if (segments.isEmpty()) {
            inFlightChunks.remove(chunkIndex)
            if (pauseUntilReady) {
                _state.value = _state.value.copy(shouldPauseForInitialLoad = false)
            }
            return
        }

        scope.launch(Dispatchers.IO) {
            try {
                _state.value = _state.value.copy(
                    isTranslating = true,
                    shouldPauseForInitialLoad = pauseUntilReady || _state.value.shouldPauseForInitialLoad,
                    errorText = null,
                    modeLabel = "جاري تجهيز الدفعة ${chunkIndex + 1} (تزامن 0 ms)..."
                )
                val out = ByteArrayOutputStream()
                var totalBytes = 0
                for (seg in segments) {
                    val data = downloadBytes(seg.url) ?: continue
                    if (totalBytes + data.size > MAX_CHUNK_BYTES) break
                    out.write(data)
                    totalBytes += data.size
                }
                val combined = out.toByteArray()
                if (combined.isNotEmpty()) {
                    val result = translator.translateMediaChunk(
                        apiKey = apiKey,
                        mediaBytes = combined,
                        mimeType = "video/mp2t",
                        chunkStartMs = segments.first().startMs
                    )
                    if (result.errorMessage != null) {
                        _state.value = _state.value.copy(
                            isTranslating = inFlightChunks.size > 1,
                            shouldPauseForInitialLoad = false,
                            errorText = result.errorMessage,
                            modeLabel = result.errorMessage
                        )
                    } else {
                        chunkCache[chunkIndex] = result.cues
                        _state.value = _state.value.copy(
                            isTranslating = inFlightChunks.size > 1,
                            shouldPauseForInitialLoad = false,
                            errorText = null,
                            readyChunks = chunkCache.size,
                            modeLabel = "تزامن 0 ms نشط • دفعات جاهزة: ${chunkCache.size}"
                        )
                    }
                } else {
                    _state.value = _state.value.copy(
                        isTranslating = inFlightChunks.size > 1,
                        shouldPauseForInitialLoad = false,
                        errorText = "تعذّر تحميل مقطع البث",
                        modeLabel = "تعذّر تحميل مقطع البث"
                    )
                }
            } catch (e: Exception) {
                _state.value = _state.value.copy(
                    isTranslating = inFlightChunks.size > 1,
                    shouldPauseForInitialLoad = false,
                    errorText = e.localizedMessage ?: "خطأ في تحضير الدفعة",
                    modeLabel = "خطأ في تحضير الدفعة"
                )
            } finally {
                inFlightChunks.remove(chunkIndex)
            }
        }
    }

    private fun findActiveCue(cues: List<SubtitleCue>, positionMs: Long): String {
        for (cue in cues) {
            if (positionMs in cue.startMs..cue.endMs) {
                return cue.text
            }
        }
        return ""
    }

    private fun parseHlsPlaylist(url: String, depth: Int = 0): List<HlsSegment> {
        if (depth > 2) return emptyList()
        val body = downloadText(url)
        if (body.isBlank() || !body.contains("#EXTM3U")) return emptyList()

        val lines = body.replace("\r\n", "\n").split("\n").map { it.trim() }
        for (i in lines.indices) {
            if (lines[i].startsWith("#EXT-X-STREAM-INF") && i + 1 < lines.size) {
                val next = lines[i + 1]
                if (next.isNotBlank() && !next.startsWith("#")) {
                    val variantUrl = resolveUrl(url, next)
                    return parseHlsPlaylist(variantUrl, depth + 1)
                }
            }
        }

        val segments = ArrayList<HlsSegment>()
        var cursorMs = 0L
        var pendingDurationMs = 0L
        for (line in lines) {
            if (line.startsWith("#EXTINF:")) {
                val durSec = line.removePrefix("#EXTINF:").substringBefore(',').trim().toDoubleOrNull() ?: 0.0
                pendingDurationMs = (durSec * 1000.0).toLong()
            } else if (line.isNotBlank() && !line.startsWith("#")) {
                val segUrl = resolveUrl(url, line)
                val dur = if (pendingDurationMs > 0L) pendingDurationMs else 4000L
                segments.add(HlsSegment(segUrl, cursorMs, cursorMs + dur))
                cursorMs += dur
                pendingDurationMs = 0L
            }
        }
        return segments
    }

    private fun resolveUrl(baseUrl: String, ref: String): String {
        return try {
            URI(baseUrl).resolve(ref).toString()
        } catch (_: Exception) {
            ref
        }
    }

    private fun downloadText(url: String): String {
        return try {
            val req = Request.Builder().url(url).build()
            httpClient.newCall(req).execute().use { resp ->
                if (resp.isSuccessful) resp.body?.string().orEmpty() else ""
            }
        } catch (_: Exception) {
            ""
        }
    }

    private fun downloadBytes(url: String): ByteArray? {
        return try {
            val req = Request.Builder().url(url).build()
            httpClient.newCall(req).execute().use { resp ->
                if (resp.isSuccessful) resp.body?.bytes() else null
            }
        } catch (_: Exception) {
            null
        }
    }

    private data class HlsSegment(
        val url: String,
        val startMs: Long,
        val endMs: Long
    )

    companion object {
        const val CHUNK_DURATION_MS = 45_000L
        private const val MAX_CHUNK_BYTES = 8 * 1024 * 1024
    }
}
