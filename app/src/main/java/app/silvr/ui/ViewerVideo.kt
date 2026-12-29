package app.silvr.ui

import android.app.Activity
import android.content.Context
import android.content.ContextWrapper
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.net.Uri
import android.util.Log
import android.view.WindowManager
import androidx.compose.foundation.Image
import androidx.compose.foundation.gestures.awaitEachGesture
import androidx.compose.foundation.gestures.awaitFirstDown
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.aspectRatio
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.IconButtonDefaults
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableLongStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.produceState
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.input.pointer.positionChanged
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalView
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.stateDescription
import androidx.compose.ui.text.style.TextAlign
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.media3.common.AudioAttributes
import androidx.media3.common.C
import androidx.media3.common.MediaItem
import androidx.media3.common.PlaybackException
import androidx.media3.common.Player
import androidx.media3.common.VideoSize
import androidx.media3.common.util.UnstableApi
import androidx.media3.exoplayer.ExoPlayer
import androidx.media3.ui.compose.PlayerSurface
import androidx.media3.ui.compose.SURFACE_TYPE_TEXTURE_VIEW
import app.silvr.capture.ClipDevelopQueue
import app.silvr.capture.ClipMeta
import app.silvr.capture.Shot
import app.silvr.capture.ShotInfo
import app.silvr.glass.adaptiveGlass
import app.silvr.ui.expressive.DevelopIndicator
import app.silvr.ui.expressive.SilvrSlider
import app.silvr.ui.expressive.StatusPill
import app.silvr.ui.expressive.StatusTone
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.withContext
import java.io.File
import kotlin.math.max

// Viewer clip states, Media3 ExoPlayer playback surface, and transport controls
// (docs/plan-video-mode.md Step 3).

private tailrec fun Context.findViewerActivity(): Activity? = when (this) {
    is Activity -> this
    is ContextWrapper -> baseContext.findViewerActivity()
    else -> null
}

internal enum class ViewerAction {
    Share,
    Favorite,
    Details,
    Delete,
    CancelDevelop,
    Edit,
    RetryDevelop,
}

internal data class ViewerToolbarSpec(
    val items: List<ViewerAction>,
    val primary: ViewerAction?,
    val shareEnabled: Boolean,
)

/** Which floating-toolbar actions and attached FAB the Viewer shows for a photo or clip state. */
internal fun viewerToolbarSpec(
    info: ShotInfo,
    inGalleryTrash: Boolean = false,
    galleryMissing: Boolean = false,
    hasDeveloped: Boolean = info.developed != null,
): ViewerToolbarSpec {
    val shareable = hasDeveloped && !inGalleryTrash && !galleryMissing
    if (info.clip == null) {
        return ViewerToolbarSpec(
            items = listOf(ViewerAction.Share, ViewerAction.Favorite, ViewerAction.Details, ViewerAction.Delete),
            primary = ViewerAction.Edit,
            shareEnabled = shareable,
        )
    }
    return when {
        hasDeveloped -> ViewerToolbarSpec(
            items = listOf(ViewerAction.Share, ViewerAction.Favorite, ViewerAction.Details, ViewerAction.Delete),
            primary = null,
            shareEnabled = shareable,
        )
        info.error != null -> ViewerToolbarSpec(
            items = listOf(ViewerAction.Details, ViewerAction.Delete),
            primary = ViewerAction.RetryDevelop,
            shareEnabled = false,
        )
        else -> ViewerToolbarSpec(
            items = listOf(ViewerAction.Details, ViewerAction.CancelDevelop),
            primary = null,
            shareEnabled = false,
        )
    }
}

/** Compact Viewer top-bar subtitle for a developed clip: `"Vision3 500T · 2383 · 24 fps · 16:9"`. */
internal fun viewerClipSubtitle(
    filmName: String,
    paperName: String?,
    clip: ClipMeta,
    isPositive: Boolean,
): String = listOfNotNull(
    shortFilmOrPaperName(filmName).takeIf { it.isNotEmpty() },
    paperName?.takeIf { !isPositive && it.isNotBlank() }?.let(::shortFilmOrPaperName)?.takeIf { it.isNotEmpty() },
    clip.fps.takeIf { it > 0 }?.let { "$it fps" },
    clip.aspect.label,
).joinToString(" · ")

/** Initial width / height ratio for a clip surface before ExoPlayer reports [VideoSize]. */
internal fun initialClipAspect(clip: ClipMeta): Float {
    val (w, h) = if (clip.outputWidth > 0 && clip.outputHeight > 0) {
        clip.outputWidth to clip.outputHeight
    } else {
        clip.outputSize()
    }
    return if (w > 0 && h > 0) w.toFloat() / h.toFloat() else 16f / 9f
}

/** Normalized `0f..1f` scrubber fraction for [positionMs] inside [durationMs]. */
internal fun playbackFraction(positionMs: Long, durationMs: Long): Float =
    if (durationMs <= 0L) 0f else (positionMs.toFloat() / durationMs.toFloat()).coerceIn(0f, 1f)

/** Target seek position in ms for a `0f..1f` scrubber [fraction] over [durationMs]. */
internal fun scrubPositionMs(fraction: Float, durationMs: Long): Long =
    if (durationMs <= 0L) 0L else (fraction.coerceIn(0f, 1f) * durationMs).toLong().coerceIn(0L, durationMs)

/** Bridges the active clip pager page's ExoPlayer with the Viewer's bottom transport bar. */
internal class ClipPlaybackController {
    var boundShotId by mutableStateOf<String?>(null)
    var isPlaying by mutableStateOf(false)
    var positionMs by mutableLongStateOf(0L)
    var durationMs by mutableLongStateOf(0L)
    var playbackError by mutableStateOf(false)
    var scrubbing by mutableStateOf(false)
    var scrubPositionMs by mutableLongStateOf(0L)

    private var togglePlayAction: (() -> Unit)? = null
    private var seekAction: ((Long) -> Unit)? = null
    private var pauseAction: (() -> Unit)? = null

    fun bind(
        shotId: String,
        initialDurationMs: Long,
        onTogglePlay: () -> Unit,
        onSeek: (Long) -> Unit,
        onPause: () -> Unit,
    ) {
        boundShotId = shotId
        isPlaying = false
        positionMs = 0L
        durationMs = initialDurationMs.coerceAtLeast(0L)
        playbackError = false
        scrubbing = false
        scrubPositionMs = 0L
        togglePlayAction = onTogglePlay
        seekAction = onSeek
        pauseAction = onPause
    }

    fun unbind(shotId: String) {
        if (boundShotId != shotId) return
        boundShotId = null
        isPlaying = false
        scrubbing = false
        togglePlayAction = null
        seekAction = null
        pauseAction = null
    }

    fun togglePlay() {
        togglePlayAction?.invoke()
    }

    fun seekTo(ms: Long) {
        val clamped = ms.coerceIn(0L, durationMs.coerceAtLeast(0L))
        positionMs = clamped
        seekAction?.invoke(clamped)
    }

    fun pause() {
        pauseAction?.invoke()
    }
}

/**
 * One video clip page inside the Viewer's [androidx.compose.foundation.pager.HorizontalPager]:
 * developing (viewfinder poster + live [DevelopIndicator]), failed (poster + error [StatusPill]),
 * or developed (ExoPlayer bound only when [current], poster shutter when offscreen or loading).
 */
@Composable
internal fun ClipPage(
    shot: Shot,
    info: ShotInfo,
    clip: ClipMeta,
    revision: Int,
    current: Boolean,
    queueProgress: ClipDevelopQueue.Progress,
    muted: Boolean,
    playback: ClipPlaybackController,
    onTapNonPlaying: () -> Unit,
    onTogglePlayAndChrome: () -> Unit,
    onPlaybackEnded: () -> Unit,
    onPausedByLifecycle: () -> Unit = {},
) {
    val state = clipTileState(shot.id, info, queueProgress)
    val developed = info.developed
    val poster by produceState<ImageBitmap?>(null, shot.id, state.status, revision) {
        value = withContext(Dispatchers.IO) { loadClipPoster(shot, state.status) }
    }

    Box(Modifier.fillMaxSize(), contentAlignment = Alignment.Center) {
        when {
            state.status == ClipStatus.Developed && developed != null && current -> {
                ActiveClipPlayer(
                    shotId = shot.id,
                    uri = developed,
                    clip = clip,
                    poster = poster,
                    muted = muted,
                    playback = playback,
                    onTogglePlayAndChrome = onTogglePlayAndChrome,
                    onPlaybackEnded = onPlaybackEnded,
                    onPausedByLifecycle = onPausedByLifecycle,
                )
            }
            else -> {
                Box(
                    Modifier
                        .fillMaxSize()
                        .pointerInput(shot.id) {
                            detectTapGestures(onTap = { onTapNonPlaying() })
                        },
                    contentAlignment = Alignment.Center,
                ) {
                    poster?.let { bmp ->
                        Image(
                            bmp,
                            contentDescription = "Video clip",
                            contentScale = ContentScale.Fit,
                            modifier = Modifier.fillMaxSize(),
                        )
                    }
                    when (state.status) {
                        ClipStatus.Developing -> DevelopIndicator(label = clipDevelopLabel(state))
                        ClipStatus.Failed -> StatusPill(text = "Develop failed", tone = StatusTone.Error)
                        ClipStatus.Developed -> Unit
                    }
                }
            }
        }
    }
}

@androidx.annotation.OptIn(UnstableApi::class)
@Composable
private fun ActiveClipPlayer(
    shotId: String,
    uri: Uri,
    clip: ClipMeta,
    poster: ImageBitmap?,
    muted: Boolean,
    playback: ClipPlaybackController,
    onTogglePlayAndChrome: () -> Unit,
    onPlaybackEnded: () -> Unit,
    onPausedByLifecycle: () -> Unit,
) {
    val context = LocalContext.current
    val view = LocalView.current
    val lifecycleOwner = LocalLifecycleOwner.current
    val player = remember(shotId, uri) {
        val audioAttributes = AudioAttributes.Builder()
            .setUsage(C.USAGE_MEDIA)
            .setContentType(C.AUDIO_CONTENT_TYPE_MOVIE)
            .build()
        ExoPlayer.Builder(context)
            .setAudioAttributes(audioAttributes, /* handleAudioFocus = */ true)
            .setHandleAudioBecomingNoisy(true)
            .build()
            .apply {
                repeatMode = Player.REPEAT_MODE_OFF
                setMediaItem(MediaItem.fromUri(uri))
                playWhenReady = false
                volume = if (muted) 0f else 1f
                prepare()
            }
    }
    var videoAspect by remember(shotId, uri) { mutableFloatStateOf(initialClipAspect(clip)) }
    var firstFrameRendered by remember(shotId, uri) { mutableStateOf(false) }
    var hasError by remember(shotId, uri) { mutableStateOf(false) }
    val endedCallback by rememberUpdatedState(onPlaybackEnded)
    val tapCallback by rememberUpdatedState(onTogglePlayAndChrome)
    val pausedByLifecycleCallback by rememberUpdatedState(onPausedByLifecycle)

    // Keep the screen awake while a clip is actively playing (chrome is hidden during playback).
    // `playing` is read once here: onDispose runs after isPlaying has already turned false, so
    // reading the state there would never clear the flag.
    val playing = playback.isPlaying
    DisposableEffect(playing, view) {
        val window = view.context.findViewerActivity()?.window
        if (playing && window != null) {
            window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        }
        onDispose {
            if (playing && window != null) {
                window.clearFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
            }
        }
    }

    LaunchedEffect(player, muted) {
        player.volume = if (muted) 0f else 1f
    }

    DisposableEffect(player, lifecycleOwner, shotId) {
        val togglePlay: () -> Unit = {
            if (player.isPlaying || (player.playWhenReady && player.playbackState == Player.STATE_BUFFERING)) {
                player.pause()
            } else {
                if (player.playbackState == Player.STATE_ENDED) player.seekTo(0L)
                player.play()
            }
        }
        playback.bind(
            shotId = shotId,
            initialDurationMs = clip.lengthMs,
            onTogglePlay = togglePlay,
            onSeek = { ms -> player.seekTo(ms) },
            onPause = { player.pause() },
        )
        val listener = object : Player.Listener {
            override fun onIsPlayingChanged(isPlaying: Boolean) {
                playback.isPlaying = isPlaying
                if (!playback.scrubbing) {
                    playback.positionMs = player.currentPosition.coerceAtLeast(0L)
                }
            }

            override fun onPlaybackStateChanged(playbackState: Int) {
                val dur = player.duration
                if (dur != C.TIME_UNSET && dur > 0L) playback.durationMs = dur
                if (playbackState == Player.STATE_ENDED) {
                    playback.isPlaying = false
                    if (playback.durationMs > 0L) playback.positionMs = playback.durationMs
                    endedCallback()
                }
            }

            override fun onVideoSizeChanged(videoSize: VideoSize) {
                if (videoSize.width > 0 && videoSize.height > 0) {
                    val ratio = (videoSize.width * videoSize.pixelWidthHeightRatio) / videoSize.height
                    if (ratio.isFinite() && ratio > 0f) videoAspect = ratio
                }
            }

            override fun onRenderedFirstFrame() {
                firstFrameRendered = true
            }

            override fun onPlayerError(error: PlaybackException) {
                Log.w("ViewerVideo", "Clip playback failed for $shotId ($uri)", error)
                hasError = true
                playback.playbackError = true
                playback.isPlaying = false
            }
        }
        val lifecycleObserver = LifecycleEventObserver { _, event ->
            if (event == Lifecycle.Event.ON_STOP) {
                player.pause()
                pausedByLifecycleCallback()
            }
        }
        player.addListener(listener)
        lifecycleOwner.lifecycle.addObserver(lifecycleObserver)
        onDispose {
            lifecycleOwner.lifecycle.removeObserver(lifecycleObserver)
            player.removeListener(listener)
            playback.unbind(shotId)
            player.release()
        }
    }

    LaunchedEffect(player, playback.isPlaying, playback.scrubbing) {
        while (playback.isPlaying && !playback.scrubbing) {
            playback.positionMs = player.currentPosition.coerceAtLeast(0L)
            val dur = player.duration
            if (dur != C.TIME_UNSET && dur > 0L) playback.durationMs = dur
            delay(100L)
        }
    }

    BoxWithConstraints(
        modifier = Modifier
            .fillMaxSize()
            .pointerInput(shotId) {
                detectTapGestures(onTap = { tapCallback() })
            },
        contentAlignment = Alignment.Center,
    ) {
        val containerRatio = if (maxHeight > Space.Zero) maxWidth / maxHeight else 1f
        val surfaceMod = if (videoAspect > containerRatio) {
            Modifier.fillMaxWidth().aspectRatio(videoAspect)
        } else {
            Modifier.fillMaxHeight().aspectRatio(videoAspect, matchHeightConstraintsFirst = true)
        }
        if (!hasError) {
            PlayerSurface(
                player = player,
                modifier = surfaceMod,
                surfaceType = SURFACE_TYPE_TEXTURE_VIEW,
            )
        }
        if (!firstFrameRendered || hasError) {
            poster?.let { bmp ->
                Image(
                    bmp,
                    contentDescription = "Video clip",
                    contentScale = ContentScale.Fit,
                    modifier = Modifier.fillMaxSize(),
                )
            }
        }
        if (hasError) {
            StatusPill(text = "Couldn't play clip", tone = StatusTone.Error)
        }
    }
}

/**
 * Scoped wrapper that reads [playback]'s 10 Hz [ClipPlaybackController.positionMs] & scrub states
 * ONLY inside this composable, preventing `ViewerContent` and `HorizontalPager` from recomposing
 * during video playback.
 */
@Composable
internal fun BoundClipTransportBar(
    playback: ClipPlaybackController,
    shotId: String,
    fallbackDurationMs: Long,
    muted: Boolean,
    onToggleMute: () -> Unit,
    modifier: Modifier = Modifier,
) {
    if (playback.playbackError) return
    val bound = playback.boundShotId == shotId
    val clipDuration = if (bound && playback.durationMs > 0L) playback.durationMs else fallbackDurationMs
    ClipTransportBar(
        isPlaying = bound && playback.isPlaying,
        positionMs = if (bound) playback.positionMs else 0L,
        durationMs = clipDuration,
        muted = muted,
        scrubbing = bound && playback.scrubbing,
        scrubPositionMs = playback.scrubPositionMs,
        onTogglePlay = { playback.togglePlay() },
        onSeekBack = {
            if (bound) playback.seekTo((playback.positionMs - 5_000L).coerceAtLeast(0L))
        },
        onScrubChange = { ms ->
            playback.scrubbing = true
            playback.scrubPositionMs = ms
        },
        onScrubFinished = {
            if (playback.scrubbing) {
                playback.seekTo(playback.scrubPositionMs)
                playback.scrubbing = false
            }
        },
        onToggleMute = onToggleMute,
        modifier = modifier,
    )
}

/**
 * Optical liquid-glass playback scrubber paired with MaterialGlass [app.silvr.glass.GlassMediaControls]
 * (morphing Play/Pause pill with beading skip-back and mute buttons) refracting the live
 * `SURFACE_TYPE_TEXTURE_VIEW` video (`blurRadius = 1 dp`).
 */
@Composable
internal fun ClipTransportBar(
    isPlaying: Boolean,
    positionMs: Long,
    durationMs: Long,
    muted: Boolean,
    scrubbing: Boolean,
    scrubPositionMs: Long,
    onTogglePlay: () -> Unit,
    onScrubChange: (Long) -> Unit,
    onScrubFinished: () -> Unit,
    onToggleMute: () -> Unit,
    modifier: Modifier = Modifier,
    onSeekBack: (() -> Unit)? = null,
) {
    val haptics = LocalHaptics.current
    val scheme = androidx.compose.material3.MaterialTheme.colorScheme
    val shownMs = if (scrubbing) scrubPositionMs else positionMs
    val safeDuration = durationMs.coerceAtLeast(0L)

    Column(
        modifier = modifier.fillMaxWidth(),
        horizontalAlignment = Alignment.CenterHorizontally,
        verticalArrangement = androidx.compose.foundation.layout.Arrangement.spacedBy(Space.x3),
    ) {
        app.silvr.glass.GlassMediaControls(
            playing = isPlaying,
            onPlayingChange = {
                haptics?.tick()
                onTogglePlay()
            },
            onLeadingAction = {
                haptics?.tick()
                if (onSeekBack != null) onSeekBack() else onScrubChange((shownMs - 5_000L).coerceAtLeast(0L))
            },
            onTrailingAction = {
                haptics?.selection()
                onToggleMute()
            },
            showSides = true,
            leadingIcon = Symbol.Reset.res,
            leadingDescription = "Back 5 seconds",
            trailingIcon = if (muted) Symbol.SoundOff.res else Symbol.Sound.res,
            trailingDescription = if (muted) "Unmute" else "Mute",
            colors = app.silvr.glass.GlassMediaControlsDefaults.colors(
                sideContainerColor = SilvrColors.photoMatteGlass,
                sideContentColor = if (muted) SilvrColors.onPhotoMatteVariant else SilvrColors.onPhotoMatte,
                pausedContainerColor = SilvrColors.photoMatteGlass,
                pausedContentColor = SilvrColors.onPhotoMatte,
                playingContainerColor = scheme.primary,
                playingContentColor = scheme.onPrimary,
            ),
            appearance = SilvrGlass.LivePanelAppearance,
            tintAlpha = SilvrGlass.TintAlphaPhoto,
        )

        Box(
            modifier = Modifier
                .fillMaxWidth()
                .adaptiveGlass(
                    cornerRadius = SilvrGlass.CornerPanel,
                    tint = SilvrColors.photoMatteGlass.copy(alpha = SilvrGlass.TintAlphaPhoto),
                    appearance = SilvrGlass.LivePanelAppearance,
                )
                .pointerInput(Unit) {
                    awaitEachGesture {
                        awaitFirstDown(requireUnconsumed = false)
                        do {
                            val event = awaitPointerEvent()
                            event.changes.forEach { if (it.positionChanged()) it.consume() }
                        } while (event.changes.any { it.pressed })
                    }
                },
        ) {
            Column(
                Modifier
                    .fillMaxWidth()
                    .padding(horizontal = Space.x4, vertical = Space.x2),
            ) {
                SilvrSlider(
                    value = playbackFraction(shownMs, safeDuration),
                    onValueChange = { fraction ->
                        onScrubChange(scrubPositionMs(fraction, safeDuration))
                    },
                    range = 0f..1f,
                    description = "Playback position",
                    valueText = "${formatTimestamp(shownMs)} of ${formatTimestamp(safeDuration)}",
                    enabled = safeDuration > 0L,
                    onValueChangeFinished = onScrubFinished,
                )
                Row(
                    Modifier.fillMaxWidth(),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = androidx.compose.foundation.layout.Arrangement.SpaceBetween,
                ) {
                    Text(
                        formatTimestamp(shownMs),
                        color = SilvrColors.onPhotoMatte,
                        style = Silvr.tabular.small,
                        maxLines = 1,
                    )
                    Text(
                        formatTimestamp(safeDuration),
                        color = SilvrColors.onPhotoMatteVariant,
                        style = Silvr.tabular.small,
                        maxLines = 1,
                    )
                }
            }
        }
    }
}

@Composable
internal fun MuteToggleButton(
    muted: Boolean,
    onToggle: () -> Unit,
    modifier: Modifier = Modifier,
) {
    val reducedMotion = rememberReducedMotion()
    val tint = if (muted) SilvrColors.onPhotoMatteVariant else SilvrColors.onPhotoMatte
    IconButton(
        onClick = onToggle,
        modifier = modifier.semantics {
            contentDescription = if (muted) "Unmute" else "Mute"
            stateDescription = if (muted) "Muted" else "Sound on"
        },
        shapes = IconButtonDefaults.shapes(
            shape = SilvrShape.Full,
            pressedShape = if (reducedMotion) SilvrShape.Full else SilvrShape.Medium,
        ),
    ) {
        Icon(
            painterResource(if (muted) Symbol.SoundOff.res else Symbol.Sound.res),
            contentDescription = null,
            tint = tint,
            modifier = Modifier.size(SilvrSize.Icon),
        )
    }
}

private fun loadClipPoster(shot: Shot, status: ClipStatus): ImageBitmap? {
    val file: File = when (status) {
        ClipStatus.Developing -> shot.viewfinder.takeIf { it.length() > 0 } ?: shot.poster.takeIf { it.length() > 0 }
        ClipStatus.Failed, ClipStatus.Developed -> shot.poster.takeIf { it.length() > 0 } ?: shot.viewfinder.takeIf { it.length() > 0 }
    } ?: return null
    return runCatching {
        val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
        BitmapFactory.decodeFile(file.path, bounds)
        if (bounds.outWidth <= 0) return null
        var sample = 1
        while (max(bounds.outWidth, bounds.outHeight) / (sample * 2) >= 2400) sample *= 2
        val bmp: Bitmap = BitmapFactory.decodeFile(file.path, BitmapFactory.Options().apply { inSampleSize = sample }) ?: return null
        bmp.asImageBitmap()
    }.getOrNull()
}
