package com.motarjama.app.ui

import android.annotation.SuppressLint
import android.graphics.Color as AndroidColor
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.webkit.JavascriptInterface
import android.webkit.WebChromeClient
import android.webkit.WebResourceRequest
import android.webkit.WebResourceResponse
import android.webkit.WebSettings
import android.webkit.WebView
import android.webkit.WebViewClient
import android.widget.FrameLayout
import androidx.activity.compose.BackHandler
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.statusBarsPadding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.BasicTextField
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.rounded.ArrowBack
import androidx.compose.material.icons.rounded.PlayCircle
import androidx.compose.material.icons.rounded.Refresh
import androidx.compose.material.icons.rounded.Shield
import androidx.compose.material.icons.rounded.Subtitles
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.viewinterop.AndroidView
import com.motarjama.app.browser.AdBlocker
import com.motarjama.app.browser.LookaheadSubtitleManager
import com.motarjama.app.overlay.OutlinedTextView
import java.net.URLEncoder
import java.nio.charset.StandardCharsets

private const val DEFAULT_HOME_URL = "https://www.google.com"

private const val VIDEO_TRACKER_JS = """
    (function() {
        if (window.__motarjamaVideoTracker) return;
        window.__motarjamaVideoTracker = true;

        function findBestVideo() {
            var videos = document.querySelectorAll('video');
            var best = null;
            for (var i = 0; i < videos.length; i++) {
                var v = videos[i];
                if (!v.paused && v.readyState >= 2) return v;
                if (!best && v.readyState >= 1) best = v;
            }
            return best;
        }

        window.__motarjamaSetPaused = function(shouldPause) {
            try {
                var v = findBestVideo();
                if (!v) return;
                if (shouldPause) {
                    if (!v.paused) {
                        window.__motarjamaAutoPaused = true;
                        v.pause();
                    }
                } else if (window.__motarjamaAutoPaused) {
                    window.__motarjamaAutoPaused = false;
                    v.play().catch(function(){});
                }
            } catch (e) {}
        };

        function reportVideoState() {
            try {
                var best = findBestVideo();
                if (best && window.MotarjamaBridge) {
                    var ms = Math.floor((best.currentTime || 0) * 1000);
                    window.MotarjamaBridge.onVideoTime(ms);
                    var src = best.currentSrc || best.src || '';
                    if (src && src.indexOf('http') === 0) {
                        window.MotarjamaBridge.onMediaDetected(src);
                    }
                    var trackEls = best.querySelectorAll('track[src]');
                    for (var k = 0; k < trackEls.length; k++) {
                        var tSrc = trackEls[k].src;
                        if (tSrc && tSrc.indexOf('http') === 0) {
                            window.MotarjamaBridge.onSubtitleDetected(tSrc);
                        }
                    }
                }
            } catch (e) {}
        }
        setInterval(reportVideoState, 150);
    })();
"""

@SuppressLint("SetJavaScriptEnabled")
@Composable
fun BrowserScreen(
    apiKey: String,
    onOpenInternalPlayer: (mediaUrl: String, subtitleUrl: String?) -> Unit,
    onClose: () -> Unit
) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    val subtitleManager = remember(apiKey) {
        LookaheadSubtitleManager(
            scope = scope,
            apiKeyProvider = { apiKey },
            appContext = context.applicationContext
        )
    }
    val syncState by subtitleManager.state.collectAsState()

    var urlInput by remember { mutableStateOf(DEFAULT_HOME_URL) }
    var blockedCount by remember { mutableIntStateOf(0) }
    var detectedMediaUrl by remember { mutableStateOf<String?>(null) }
    var detectedSubtitleUrl by remember { mutableStateOf<String?>(null) }
    var webViewRef by remember { mutableStateOf<WebView?>(null) }
    var customView by remember { mutableStateOf<View?>(null) }
    var customViewCallback by remember { mutableStateOf<WebChromeClient.CustomViewCallback?>(null) }
    var wasPausedByManager by remember { mutableStateOf(false) }

    fun capturePossibleMedia(url: String) {
        val lower = url.lowercase()
        if (lower.contains(".m3u8") || lower.contains(".mp4")) {
            // Prefer HLS playlist URL over individual .mp4 if already captured.
            if (detectedMediaUrl == null || (lower.contains(".m3u8") && !detectedMediaUrl!!.lowercase().contains(".m3u8"))) {
                detectedMediaUrl = url
            }
        }
    }

    fun capturePossibleSubtitle(url: String) {
        val lower = url.lowercase()
        if (lower.contains(".vtt") || lower.contains(".srt") || lower.contains("/api/timedtext")) {
            detectedSubtitleUrl = url
        }
    }

    // Auto-pause while first subtitle/HLS chunk loads, then auto-resume at 0 ms sync!
    LaunchedEffect(syncState.shouldPauseForInitialLoad) {
        if (syncState.shouldPauseForInitialLoad) {
            wasPausedByManager = true
            webViewRef?.evaluateJavascript("window.__motarjamaSetPaused && window.__motarjamaSetPaused(true);", null)
        } else if (wasPausedByManager) {
            wasPausedByManager = false
            webViewRef?.evaluateJavascript("window.__motarjamaSetPaused && window.__motarjamaSetPaused(false);", null)
        }
    }

    fun navigateTo(rawInput: String) {
        val trimmed = rawInput.trim()
        if (trimmed.isEmpty()) return
        val target = when {
            trimmed.startsWith("http://") || trimmed.startsWith("https://") -> trimmed
            trimmed.contains(".") && !trimmed.contains(" ") -> "https://$trimmed"
            else -> {
                val encoded = URLEncoder.encode(trimmed, StandardCharsets.UTF_8.name())
                "https://www.google.com/search?q=$encoded"
            }
        }
        urlInput = target
        detectedMediaUrl = null
        detectedSubtitleUrl = null
        subtitleManager.resetForNewPage()
        webViewRef?.loadUrl(target)
    }

    BackHandler {
        when {
            customView != null -> {
                customViewCallback?.onCustomViewHidden()
                customView = null
                customViewCallback = null
            }
            webViewRef?.canGoBack() == true -> webViewRef?.goBack()
            else -> onClose()
        }
    }

    DisposableEffect(Unit) {
        onDispose {
            subtitleManager.resetForNewPage()
            webViewRef?.stopLoading()
            webViewRef?.destroy()
        }
    }

    Box(
        modifier = Modifier
            .fillMaxSize()
            .background(Color(0xFF060B10))
    ) {
        Column(
            modifier = Modifier
                .fillMaxSize()
                .statusBarsPadding()
        ) {
            // Compact Ad-Free Browser Top Bar
            Surface(
                color = Color(0xFF0B141E),
                modifier = Modifier.fillMaxWidth()
            ) {
                Column(
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(horizontal = 8.dp, vertical = 6.dp),
                    verticalArrangement = Arrangement.spacedBy(4.dp)
                ) {
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        IconButton(
                            onClick = onClose,
                            modifier = Modifier.size(38.dp)
                        ) {
                            Icon(
                                imageVector = Icons.AutoMirrored.Rounded.ArrowBack,
                                contentDescription = "رجوع",
                                tint = Color.White
                            )
                        }

                        Box(
                            modifier = Modifier
                                .weight(1f)
                                .height(38.dp)
                                .background(Color(0xFF142230), RoundedCornerShape(12.dp))
                                .padding(horizontal = 12.dp),
                            contentAlignment = Alignment.CenterStart
                        ) {
                            BasicTextField(
                                value = urlInput,
                                onValueChange = { urlInput = it },
                                singleLine = true,
                                textStyle = TextStyle(
                                    color = Color.White,
                                    fontSize = 13.sp
                                ),
                                cursorBrush = SolidColor(Color(0xFF22D3EE)),
                                keyboardOptions = KeyboardOptions(
                                    keyboardType = KeyboardType.Uri,
                                    imeAction = ImeAction.Go
                                ),
                                keyboardActions = KeyboardActions(
                                    onGo = { navigateTo(urlInput) }
                                ),
                                modifier = Modifier.fillMaxWidth()
                            )
                        }

                        Spacer(Modifier.width(6.dp))

                        // Ad-block shield counter
                        Row(
                            verticalAlignment = Alignment.CenterVertically,
                            modifier = Modifier
                                .background(Color(0xFF0D281E), RoundedCornerShape(10.dp))
                                .padding(horizontal = 7.dp, vertical = 5.dp)
                        ) {
                            Icon(
                                imageVector = Icons.Rounded.Shield,
                                contentDescription = "مانع الإعلانات",
                                tint = Color(0xFF22C55E),
                                modifier = Modifier.size(16.dp)
                            )
                            Spacer(Modifier.width(3.dp))
                            Text(
                                text = blockedCount.toString(),
                                color = Color(0xFF22C55E),
                                fontSize = 11.sp,
                                fontWeight = FontWeight.Bold
                            )
                        }

                        IconButton(
                            onClick = { webViewRef?.reload() },
                            modifier = Modifier.size(36.dp)
                        ) {
                            Icon(
                                imageVector = Icons.Rounded.Refresh,
                                contentDescription = "تحديث",
                                tint = Color.White,
                                modifier = Modifier.size(20.dp)
                            )
                        }
                    }

                    // Minimal status line
                    val labelColor = when {
                        syncState.errorText != null -> Color(0xFFF87171)
                        syncState.isTranslating -> Color(0xFF22D3EE)
                        else -> Color(0xFF22C55E)
                    }
                    Text(
                        text = syncState.modeLabel,
                        color = labelColor,
                        fontSize = 11.sp,
                        fontWeight = FontWeight.Medium,
                        modifier = Modifier.padding(horizontal = 10.dp)
                    )
                }
            }

            // WebView + floating "Open in internal player" button + subtitle overlay
            Box(
                modifier = Modifier
                    .weight(1f)
                    .fillMaxWidth()
            ) {
                AndroidView(
                    factory = { ctx ->
                        WebView(ctx).apply {
                            layoutParams = ViewGroup.LayoutParams(
                                ViewGroup.LayoutParams.MATCH_PARENT,
                                ViewGroup.LayoutParams.MATCH_PARENT
                            )
                            setBackgroundColor(AndroidColor.BLACK)

                            settings.apply {
                                javaScriptEnabled = true
                                domStorageEnabled = true
                                mediaPlaybackRequiresUserGesture = false
                                mixedContentMode = WebSettings.MIXED_CONTENT_COMPATIBILITY_MODE
                                setSupportMultipleWindows(true)
                                javaScriptCanOpenWindowsAutomatically = false
                                builtInZoomControls = true
                                displayZoomControls = false
                                loadWithOverviewMode = true
                                useWideViewPort = true
                            }

                            addJavascriptInterface(
                                object {
                                    @JavascriptInterface
                                    fun onVideoTime(positionMs: Long) {
                                        subtitleManager.onVideoPositionMs(positionMs)
                                    }

                                    @JavascriptInterface
                                    fun onMediaDetected(url: String) {
                                        post { capturePossibleMedia(url) }
                                        subtitleManager.onPossibleMediaUrl(url)
                                    }

                                    @JavascriptInterface
                                    fun onSubtitleDetected(url: String) {
                                        post { capturePossibleSubtitle(url) }
                                        subtitleManager.onPossibleSubtitleUrl(url)
                                    }
                                },
                                "MotarjamaBridge"
                            )

                            webViewClient = object : WebViewClient() {
                                override fun shouldInterceptRequest(
                                    view: WebView?,
                                    request: WebResourceRequest?
                                ): WebResourceResponse? {
                                    val reqUrl = request?.url?.toString().orEmpty()
                                    if (reqUrl.isNotEmpty()) {
                                        if (AdBlocker.shouldBlock(reqUrl)) {
                                            view?.post { blockedCount++ }
                                            return AdBlocker.emptyResponse()
                                        }
                                        view?.post {
                                            capturePossibleSubtitle(reqUrl)
                                            capturePossibleMedia(reqUrl)
                                        }
                                        subtitleManager.onPossibleSubtitleUrl(reqUrl)
                                        subtitleManager.onPossibleMediaUrl(reqUrl)
                                    }
                                    return super.shouldInterceptRequest(view, request)
                                }

                                override fun shouldOverrideUrlLoading(
                                    view: WebView?,
                                    request: WebResourceRequest?
                                ): Boolean {
                                    val nextUrl = request?.url?.toString().orEmpty()
                                    if (AdBlocker.shouldBlock(nextUrl)) {
                                        blockedCount++
                                        return true
                                    }
                                    if (nextUrl.startsWith("http://") || nextUrl.startsWith("https://")) {
                                        urlInput = nextUrl
                                        return false
                                    }
                                    return true
                                }

                                override fun onPageFinished(view: WebView?, url: String?) {
                                    super.onPageFinished(view, url)
                                    if (!url.isNullOrBlank()) {
                                        urlInput = url
                                    }
                                    view?.evaluateJavascript(AdBlocker.COSMETIC_CLEANUP_JS, null)
                                    view?.evaluateJavascript(VIDEO_TRACKER_JS, null)
                                }
                            }

                            webChromeClient = object : WebChromeClient() {
                                override fun onCreateWindow(
                                    view: WebView?,
                                    isDialog: Boolean,
                                    isUserGesture: Boolean,
                                    resultMsg: android.os.Message?
                                ): Boolean {
                                    blockedCount++
                                    return false
                                }

                                override fun onShowCustomView(
                                    view: View?,
                                    callback: CustomViewCallback?
                                ) {
                                    if (customView != null) {
                                        callback?.onCustomViewHidden()
                                        return
                                    }
                                    customView = view
                                    customViewCallback = callback
                                }

                                override fun onHideCustomView() {
                                    customView = null
                                    customViewCallback?.onCustomViewHidden()
                                    customViewCallback = null
                                }
                            }

                            webViewRef = this
                            loadUrl(DEFAULT_HOME_URL)
                        }
                    },
                    modifier = Modifier.fillMaxSize()
                )

                // Fullscreen video container
                customView?.let { fsView ->
                    AndroidView(
                        factory = { ctx ->
                            FrameLayout(ctx).apply {
                                setBackgroundColor(AndroidColor.BLACK)
                                (fsView.parent as? ViewGroup)?.removeView(fsView)
                                addView(
                                    fsView,
                                    FrameLayout.LayoutParams(
                                        ViewGroup.LayoutParams.MATCH_PARENT,
                                        ViewGroup.LayoutParams.MATCH_PARENT
                                    )
                                )
                            }
                        },
                        modifier = Modifier.fillMaxSize()
                    )
                }

                // Floating action button to jump straight into the internal player when a video URL is caught
                detectedMediaUrl?.let { mediaUrl ->
                    Button(
                        onClick = {
                            webViewRef?.evaluateJavascript("window.__motarjamaSetPaused && window.__motarjamaSetPaused(true);", null)
                            onOpenInternalPlayer(mediaUrl, detectedSubtitleUrl)
                        },
                        colors = ButtonDefaults.buttonColors(
                            containerColor = Color(0xFF0E7490),
                            contentColor = Color.White
                        ),
                        shape = RoundedCornerShape(16.dp),
                        modifier = Modifier
                            .align(Alignment.BottomStart)
                            .padding(start = 14.dp, bottom = 18.dp)
                    ) {
                        Icon(
                            imageVector = Icons.Rounded.PlayCircle,
                            contentDescription = null,
                            modifier = Modifier.size(20.dp)
                        )
                        Spacer(Modifier.width(6.dp))
                        Text(
                            text = "فتح بالمشغّل الداخلي",
                            fontSize = 13.sp,
                            fontWeight = FontWeight.Bold
                        )
                    }
                }

                // In-video subtitle loading/preparation badge
                if (syncState.shouldPauseForInitialLoad) {
                    Surface(
                        color = Color(0xCC06121C),
                        shape = RoundedCornerShape(18.dp),
                        modifier = Modifier.align(Alignment.Center)
                    ) {
                        Row(
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.spacedBy(12.dp),
                            modifier = Modifier.padding(horizontal = 20.dp, vertical = 14.dp)
                        ) {
                            CircularProgressIndicator(
                                color = Color(0xFF22D3EE),
                                strokeWidth = 2.5.dp,
                                modifier = Modifier.size(22.dp)
                            )
                            Icon(
                                imageVector = Icons.Rounded.Subtitles,
                                contentDescription = null,
                                tint = Color(0xFF22C55E),
                                modifier = Modifier.size(22.dp)
                            )
                            Text(
                                text = syncState.modeLabel,
                                color = Color.White,
                                fontSize = 13.sp,
                                fontWeight = FontWeight.SemiBold
                            )
                        }
                    }
                }

                // Pure 25sp outlined Arabic subtitle bar (transparent 0% background) synced with video time
                if (syncState.activeSubtitle.isNotBlank()) {
                    AndroidView(
                        factory = { ctx ->
                            OutlinedTextView(ctx).apply {
                                textSize = 25f
                                gravity = Gravity.CENTER_HORIZONTAL or Gravity.BOTTOM
                                maxLines = 2
                                setPadding(24, 8, 24, 24)
                            }
                        },
                        update = { view ->
                            view.text = syncState.activeSubtitle
                        },
                        modifier = Modifier
                            .align(Alignment.BottomCenter)
                            .fillMaxWidth()
                            .padding(horizontal = 12.dp, vertical = 18.dp)
                    )
                }
            }
        }
    }
}
