@file:OptIn(ExperimentalTvMaterial3Api::class)

package com.phtv.app.ui.player

import android.util.Log
import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import androidx.activity.compose.BackHandler
import androidx.compose.foundation.background
import androidx.compose.foundation.focusable
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.statusBarsPadding
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableLongStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.input.key.Key
import androidx.compose.ui.input.key.KeyEventType
import androidx.compose.ui.input.key.key
import androidx.compose.ui.input.key.onKeyEvent
import androidx.compose.ui.input.key.type
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.zIndex
import androidx.compose.ui.viewinterop.AndroidView
import androidx.media3.common.MediaItem
import androidx.media3.common.MimeTypes
import androidx.media3.common.PlaybackException
import androidx.media3.common.Player
import androidx.media3.common.util.UnstableApi
import androidx.media3.datasource.DefaultHttpDataSource
import androidx.media3.exoplayer.ExoPlayer
import androidx.media3.exoplayer.source.DefaultMediaSourceFactory
import androidx.media3.ui.AspectRatioFrameLayout
import androidx.media3.ui.PlayerView
import androidx.tv.material3.ExperimentalTvMaterial3Api
import androidx.tv.material3.MaterialTheme
import androidx.tv.material3.Text
import com.phtv.app.R
import com.phtv.app.core.model.StreamSource
import com.phtv.app.core.network.PhHttp
import com.phtv.app.data.PornhubRepository
import com.phtv.app.ui.input.swallowPointerInput
import com.phtv.app.ui.input.swipeToSeek
import kotlinx.coroutines.delay

private const val TAG = "PHTV-PLAYER"
private const val SEEK_MS = 10_000L
private val Accent = Color(0xFFFF9000)

/** mm:ss, or h:mm:ss once the video runs past an hour. */
private fun formatTime(ms: Long): String {
    val total = (ms / 1000).coerceAtLeast(0)
    val h = total / 3600
    val m = (total % 3600) / 60
    val s = total % 60
    return if (h > 0) "%d:%02d:%02d".format(h, m, s) else "%d:%02d".format(m, s)
}

/**
 * Fullscreen Media3 player. D-pad is handled in Compose (PlayerView is made non-focusable so it can't
 * steal keys to pop its controller):
 *  - LEFT/RIGHT seek ±10s instantly, no controls shown.
 *  - OK toggles play/pause.
 *  - Back reveals the controls (progress bar); a second Back exits.
 * Highest quality first, silently stepping down (HLS → MP4) on error.
 */
@androidx.annotation.OptIn(UnstableApi::class)
@Composable
fun PlayerScreen(viewkey: String, onBack: () -> Unit) {
    val context = LocalContext.current
    val repo = remember { PornhubRepository() }
    var sources by remember { mutableStateOf<List<StreamSource>>(emptyList()) }
    var currentIndex by remember { mutableIntStateOf(0) }
    var error by remember { mutableStateOf<String?>(null) }
    var loading by remember { mutableStateOf(true) }
    var title by remember { mutableStateOf("") }
    var controllerVisible by remember { mutableStateOf(false) }
    var initialControlsShown by remember { mutableStateOf(false) }
    val keyFocus = remember { FocusRequester() }
    // Non-null only while a swipe-scrub is in flight; drives the preview and the seek on release.
    var scrubTargetMs by remember { mutableStateOf<Long?>(null) }
    var scrubDeltaMs by remember { mutableLongStateOf(0L) }
    var scrubAnchorMs by remember { mutableLongStateOf(0L) }
    val latestOnBack by rememberUpdatedState(onBack)

    val player = remember {
        val http = DefaultHttpDataSource.Factory()
            .setUserAgent(PhHttp.USER_AGENT)
            .setDefaultRequestProperties(mapOf("Referer" to "${PhHttp.BASE}/"))
        ExoPlayer.Builder(context).setMediaSourceFactory(DefaultMediaSourceFactory(http)).build()
    }

    val playerView = remember {
        // Inflated from XML so the surface is a TextureView (see player_view.xml) — this prevents the
        // transient "stuck stretched" glitch on portrait videos that a SurfaceView can exhibit.
        (LayoutInflater.from(context).inflate(R.layout.player_view, null) as PlayerView).apply {
            this.player = player
            controllerAutoShow = false
            controllerShowTimeoutMs = 2000 // controls (and title) auto-hide 2s after they're revealed
            // Pillarbox portrait videos instead of stretching them to fill a 16:9 surface.
            resizeMode = AspectRatioFrameLayout.RESIZE_MODE_FIT
            // We own the D-pad in Compose, so stop the view (and its controls) from consuming keys.
            isFocusable = false
            isFocusableInTouchMode = false
            descendantFocusability = ViewGroup.FOCUS_BLOCK_DESCENDANTS
            setControllerVisibilityListener(
                PlayerView.ControllerVisibilityListener { vis -> controllerVisible = vis == View.VISIBLE },
            )
        }
    }

    fun play(index: Int) {
        val s = sources.getOrNull(index) ?: return
        Log.d(TAG, "play index=$index quality=${s.qualityLabel} hls=${s.isHls}")
        val item = MediaItem.Builder().setUri(s.url)
        if (s.isHls) item.setMimeType(MimeTypes.APPLICATION_M3U8)
        player.setMediaItem(item.build())
        player.prepare()
        player.playWhenReady = true
    }

    DisposableEffect(Unit) {
        val listener = object : Player.Listener {
            override fun onPlayerError(e: PlaybackException) {
                Log.e(TAG, "error=${e.errorCodeName} at index=$currentIndex", e)
                if (currentIndex + 1 < sources.size) {
                    loading = true
                    currentIndex += 1
                    Log.w(TAG, "falling back -> index=$currentIndex")
                    play(currentIndex)
                } else {
                    loading = false
                    error = "Can't play this video — it may be geo-restricted, premium, or unavailable."
                    playerView.useController = false
                }
            }

            override fun onPlaybackStateChanged(state: Int) {
                Log.d(TAG, "state=$state (2=BUFFERING,3=READY,4=ENDED)")
                if (state == Player.STATE_READY) {
                    loading = false
                }
                if (state == Player.STATE_ENDED) latestOnBack() // auto-return to the grid when finished
            }
        }
        player.addListener(listener)
        onDispose {
            player.removeListener(listener)
            player.release()
        }
    }

    LaunchedEffect(viewkey) {
        try {
            val streams = repo.resolveStreams(viewkey)
            title = streams.title
            sources = streams.sources
            if (sources.isEmpty()) {
                loading = false
                error = "No playable stream found"
            } else {
                currentIndex = 0
                play(0)
            }
        } catch (t: Throwable) {
            Log.e(TAG, "resolve/play failed for $viewkey", t)
            loading = false
            error = t.message ?: "Failed to load video"
        }
    }

    // Retry so the player reliably takes focus from the content once it releases it (enables D-pad seek).
    LaunchedEffect(Unit) { repeat(5) { runCatching { keyFocus.requestFocus() }; delay(60) } }

    // READY attaches the AndroidView on the next composition. Reveal controls only after that attachment.
    LaunchedEffect(loading, error) {
        if (!loading && error == null && !initialControlsShown) {
            initialControlsShown = true
            playerView.showController()
        }
    }

    // Back dismisses the controls if they're showing; otherwise it leaves the player.
    BackHandler {
        when {
            error != null -> onBack()
            controllerVisible -> playerView.hideController()
            else -> onBack()
        }
    }

    Box(
        Modifier
            .fillMaxSize()
            .background(Color.Black)
            // Browse stays composed underneath this overlay and its cards are now tappable, so the
            // player must register as a hit target. This also covers the loading and error windows,
            // where the AndroidView below isn't composed at all. Deliberately non-consuming:
            // consuming would make Compose's view-interop filter cancel PlayerView's own touches.
            .swallowPointerInput()
            // Drag left/right to scrub. Disabled while the controller is up so its seek bar keeps
            // ownership; taps are untouched, so tap-to-show-controls still reaches PlayerView.
            .swipeToSeek(
                enabled = { !controllerVisible && error == null && !loading },
                onSeekStart = { scrubAnchorMs = player.currentPosition },
                onSeekDelta = { delta ->
                    val duration = player.duration
                    val upperBound = if (duration > 0) duration else Long.MAX_VALUE
                    scrubDeltaMs = delta
                    scrubTargetMs = (scrubAnchorMs + delta).coerceIn(0L, upperBound)
                },
                onSeekEnd = {
                    scrubTargetMs?.let { player.seekTo(it) }
                    scrubTargetMs = null
                },
            )
            .focusRequester(keyFocus)
            .onKeyEvent { ev ->
                if (ev.type != KeyEventType.KeyDown) return@onKeyEvent false
                when (ev.key) {
                    Key.DirectionLeft -> {
                        player.seekTo((player.currentPosition - SEEK_MS).coerceAtLeast(0)); true
                    }
                    Key.DirectionRight -> {
                        player.seekTo(player.currentPosition + SEEK_MS); true
                    }
                    Key.DirectionCenter, Key.Enter -> {
                        player.playWhenReady = !player.playWhenReady
                        playerView.showController(); true
                    }
                    Key.DirectionUp, Key.DirectionDown -> { playerView.showController(); true }
                    else -> false
                }
            }
            .focusable(),
    ) {
        // TextureView-backed AndroidViews can render above later Compose siblings despite zIndex.
        // Keep it detached until READY so the loading UI is guaranteed to remain visible.
        if (!loading && error == null) {
            AndroidView(factory = { playerView }, modifier = Modifier.fillMaxSize())
        }

        // Title bar across the top, shown together with the player controls.
        if (controllerVisible && title.isNotBlank()) {
            Box(
                Modifier
                    .align(Alignment.TopStart)
                    .fillMaxWidth()
                    .background(Brush.verticalGradient(listOf(Color.Black.copy(alpha = 0.75f), Color.Transparent)))
                    // Video stays edge to edge; only the title needs to clear the status bar.
                    .statusBarsPadding()
                    .padding(horizontal = 32.dp, vertical = 20.dp),
            ) {
                Text(
                    title,
                    color = Color.White,
                    style = MaterialTheme.typography.titleLarge,
                    maxLines = 2,
                    overflow = TextOverflow.Ellipsis,
                )
            }
        }

        // Scrub preview: where the swipe will land, and by how much. Replaces the seek bar while the
        // controller is hidden, so a blind drag isn't the only feedback.
        scrubTargetMs?.let { target ->
            Column(
                Modifier
                    .align(Alignment.Center)
                    .zIndex(3f)
                    .background(Color.Black.copy(alpha = 0.7f))
                    .padding(horizontal = 28.dp, vertical = 16.dp),
                horizontalAlignment = Alignment.CenterHorizontally,
            ) {
                Text(
                    formatTime(target) + if (player.duration > 0) "  /  ${formatTime(player.duration)}" else "",
                    color = Color.White,
                    style = MaterialTheme.typography.headlineSmall,
                )
                Spacer(Modifier.height(4.dp))
                val seconds = scrubDeltaMs / 1000
                Text(
                    (if (seconds >= 0) "+" else "−") + "${kotlin.math.abs(seconds)}s",
                    color = Accent,
                    style = MaterialTheme.typography.titleMedium,
                )
            }
        }

        if (loading) {
            Box(
                Modifier
                    .fillMaxSize()
                    .zIndex(1f)
                    .background(Color.Black),
                contentAlignment = Alignment.Center,
            ) {
                Column(horizontalAlignment = Alignment.CenterHorizontally) {
                    CircularProgressIndicator(color = Accent)
                    Spacer(Modifier.height(16.dp))
                    Text("Loading video…", color = Color.White, style = MaterialTheme.typography.titleMedium)
                    Spacer(Modifier.height(8.dp))
                    Text(
                        "Connecting to PornHub — retries may take a few seconds",
                        color = Color.White.copy(alpha = 0.65f),
                    )
                }
            }
        }

        error?.let { message ->
            Column(
                Modifier.align(Alignment.Center).zIndex(2f).padding(40.dp),
                horizontalAlignment = Alignment.CenterHorizontally,
            ) {
                Text("⚠  $message", color = Color.White, style = MaterialTheme.typography.headlineSmall)
                Spacer(Modifier.height(8.dp))
                Text("Press Back to return", color = Color.White.copy(alpha = 0.7f))
            }
        }
    }
}
