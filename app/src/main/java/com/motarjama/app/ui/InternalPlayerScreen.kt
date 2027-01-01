package com.motarjama.app.ui

import android.net.Uri
import android.view.Gravity
import android.view.ViewGroup
import android.widget.MediaController
import android.widget.VideoView
import androidx.activity.compose.BackHandler
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.statusBarsPadding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.rounded.ArrowBack
import androidx.compose.material.icons.rounded.Subtitles
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.viewinterop.AndroidView
import com.motarjama.app.browser.LookaheadSubtitleManager
import com.motarjama.app.overlay.OutlinedTextView
import kotlinx.coroutines.delay

/**
 * Fullscreen internal video player using Android's built-in VideoView + MediaController.
 *
 * Passes applicationContext into [LookaheadSubtitleManager] so direct `.mp4` streams without
 * caption files extract 45-second audio chunks locally and translate them via Gemini before
 * playback resumes at 0 ms sync, with a visible subtitle badge + loading bar underneath.
 */
@Composable
fun InternalPlayerScreen(
    mediaUrl: String,
    subtitleUrl: String?,
    apiKey: String,
    onBack: () -> Unit
) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    val subtitleManager = remember(mediaUrl, subtitleUrl, apiKey) {
        LookaheadSubtitleManager(
            scope = scope,
            apiKeyProvider = { apiKey },
            appContext = context.applicationContext
        )
    }
    val syncState by subtitleManager.state.collectAsState()

    var videoViewRef by remember { mutableStateOf<VideoView?>(null) }
    var isPrepared by remember { mutableStateOf(false) }
    var wasPausedForLoad by remember { mutableStateOf(false) }

    LaunchedEffect(mediaUrl, subtitleUrl) {
        subtitleManager.resetForNewPage()
        if (!subtitleUrl.isNullOrBlank()) {
            subtitleManager.onPossibleSubtitleUrl(subtitleUrl)
        }
        subtitleManager.onPossibleMediaUrl(mediaUrl)
    }

    // Auto-pause while first subtitle/MP4/HLS chunk loads, then auto-resume at 0 ms sync.
    LaunchedEffect(syncState.shouldPauseForInitialLoad, isPrepared) {
        val vv = videoViewRef ?: return@LaunchedEffect
        if (!isPrepared) return@LaunchedEffect
        if (syncState.shouldPauseForInitialLoad) {
            if (vv.isPlaying) {
                wasPausedForLoad = true
                vv.pause()
            }
        } else if (wasPausedForLoad) {
            wasPausedForLoad = false
            vv.start()
        }
    }

    // Poll playback position smoothly every 120 ms for exact 0 ms subtitle sync.
    LaunchedEffect(isPrepared) {
        while (true) {
            val vv = videoViewRef
            if (vv != null && isPrepared) {
                val posMs = try {
                    vv.currentPosition.toLong()
                } catch (_: Exception) {
                    0L
                }
                subtitleManager.onVideoPositionMs(posMs)
            }
            delay(120L)
        }
    }

    BackHandler {
        videoViewRef?.stopPlayback()
        onBack()
    }

    DisposableEffect(Unit) {
        onDispose {
            subtitleManager.resetForNewPage()
            videoViewRef?.stopPlayback()
        }
    }

    Box(
        modifier = Modifier
            .fillMaxSize()
            .background(Color.Black)
    ) {
        // Video surface
        AndroidView(
            factory = { ctx ->
                VideoView(ctx).apply {
                    layoutParams = ViewGroup.LayoutParams(
                        ViewGroup.LayoutParams.MATCH_PARENT,
                        ViewGroup.LayoutParams.MATCH_PARENT
                    )
                    val controller = MediaController(ctx)
                    controller.setAnchorView(this)
                    setMediaController(controller)

                    setOnPreparedListener { mp ->
                        mp.isLooping = false
                        isPrepared = true
                        if (!syncState.shouldPauseForInitialLoad) {
                            start()
                        } else {
                            wasPausedForLoad = true
                        }
                    }

                    setOnErrorListener { _, _, _ ->
                        isPrepared = false
                        false
                    }

                    setVideoURI(Uri.parse(mediaUrl))
                    videoViewRef = this
                }
            },
            modifier = Modifier
                .fillMaxSize()
                .align(Alignment.Center)
        )

        // Minimal top back bar
        Row(
            verticalAlignment = Alignment.CenterVertically,
            modifier = Modifier
                .align(Alignment.TopStart)
                .statusBarsPadding()
                .padding(10.dp)
                .background(Color(0x9906121C), RoundedCornerShape(14.dp))
                .padding(horizontal = 4.dp, vertical = 2.dp)
        ) {
            IconButton(
                onClick = {
                    videoViewRef?.stopPlayback()
                    onBack()
                },
                modifier = Modifier.size(38.dp)
            ) {
                Icon(
                    imageVector = Icons.AutoMirrored.Rounded.ArrowBack,
                    contentDescription = "رجوع",
                    tint = Color.White
                )
            }
            Text(
                text = "المشغّل الداخلي",
                color = Color.White,
                fontSize = 13.sp,
                fontWeight = FontWeight.SemiBold,
                modifier = Modifier.padding(end = 10.dp)
            )
        }

        // Subtitle badge with loading bar right underneath it
        Surface(
            color = Color(0xCC06121C),
            shape = RoundedCornerShape(16.dp),
            modifier = Modifier
                .align(
                    if (syncState.shouldPauseForInitialLoad) Alignment.Center else Alignment.TopEnd
                )
                .then(
                    if (syncState.shouldPauseForInitialLoad) {
                        Modifier.padding(16.dp)
                    } else {
                        Modifier
                            .statusBarsPadding()
                            .padding(top = 12.dp, end = 12.dp)
                    }
                )
        ) {
            Column(
                horizontalAlignment = Alignment.CenterHorizontally,
                verticalArrangement = Arrangement.spacedBy(6.dp),
                modifier = Modifier.padding(horizontal = 14.dp, vertical = 10.dp)
            ) {
                Row(
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(8.dp)
                ) {
                    Icon(
                        imageVector = Icons.Rounded.Subtitles,
                        contentDescription = "الترجمة",
                        tint = when {
                            syncState.errorText != null -> Color(0xFFF87171)
                            syncState.isTranslating -> Color(0xFF22D3EE)
                            else -> Color(0xFF22C55E)
                        },
                        modifier = Modifier.size(20.dp)
                    )
                    Text(
                        text = syncState.modeLabel,
                        color = Color.White,
                        fontSize = 12.sp,
                        fontWeight = FontWeight.Medium
                    )
                }

                if (syncState.shouldPauseForInitialLoad || syncState.isTranslating) {
                    LinearProgressIndicator(
                        color = Color(0xFF22D3EE),
                        trackColor = Color(0x44FFFFFF),
                        modifier = Modifier
                            .width(190.dp)
                            .height(4.dp)
                            .clip(RoundedCornerShape(2.dp))
                    )
                }
            }
        }

        // Pure 25sp outlined Arabic subtitle bar (transparent 0% background) synced to playback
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
                    .padding(horizontal = 12.dp, vertical = 56.dp)
            )
        }
    }
}
