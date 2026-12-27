package me.lsong.mytv.playback

import me.lsong.mytv.domain.playback.PlaybackRequest

import android.view.SurfaceView
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.Stable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.platform.LocalContext
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver

/**
 * 播放器状态
 */
@Stable
class PlaybackState(
    private val instance: PlayerEngine,
    private val defaultAspectRatioProvider: () -> Float? = { null },
    initiallyForeground: Boolean = true,
) {
    /** 视频宽高比 */
    var aspectRatio by mutableFloatStateOf(16f / 9f)

    /** 错误 */
    var error by mutableStateOf<String?>(null)

    /** 元数据 */
    var metadata by mutableStateOf(PlayerEngine.Metadata())

    var isBuffering by mutableStateOf(false)
        private set

    var isReleased: Boolean = false
        private set

    private var playRequested by mutableStateOf(true)
    val isPaused get() = !playRequested
    var isForeground by mutableStateOf(initiallyForeground)
        private set

    private var request: PlaybackRequest? = null
    private var mediaAttached = false
    private var savedDuration = 0L
    private var surfaceView: SurfaceView? = null

    fun prepare(request: PlaybackRequest) {
        if (isReleased) return
        this.request = request
        error = null
        savedDuration = 0
        playRequested = request.playWhenReady
        if (isForeground) prepareMedia(request)
    }

    private fun prepareMedia(request: PlaybackRequest) {
        mediaAttached = true
        isBuffering = true
        if (isPaused) instance.pause()
        instance.prepare(request.copy(playWhenReady = playRequested))
        if (this.request === request && playRequested && error == null) instance.play()
    }

    /** The engine can be stalled without producing an explicit player error. */
    fun reportFailure(reason: String) {
        error = reason
        isBuffering = false
        pause()
    }

    fun setSpeed(value: Float) { if (!isReleased) instance.speed = value }
    fun setDisplayAspectRatio(ratio: Float?) { if (!isReleased) instance.setDisplayAspectRatio(ratio) }

    val positionMs: Long get() {
        val start = request?.startPositionMs ?: 0
        if (!mediaAttached) return start
        val position = instance.positionMs.coerceAtLeast(0)
        return if (position == 0L && (isBuffering || error != null)) start else position
    }

    val durationMs: Long get() = if (mediaAttached) instance.durationMs.takeIf { it > 0 } ?: savedDuration else savedDuration

    fun seekTo(positionMs: Long) {
        val target = positionMs.coerceAtLeast(0)
        request = request?.copy(startPositionMs = target)
        if (mediaAttached) instance.seekTo(target)
    }

    fun play() {
        playRequested = true
        if (mediaAttached) instance.play()
    }

    fun pause() {
        playRequested = false
        if (mediaAttached) instance.pause()
    }

    private fun captureProgress() {
        if (!mediaAttached) return
        request?.takeUnless { it.live }?.let { request = it.copy(startPositionMs = positionMs) }
        savedDuration = durationMs
    }

    internal fun onHostStopped() {
        if (!isForeground || isReleased) return
        isForeground = false
        captureProgress()
        if (mediaAttached) {
            mediaAttached = false
            instance.stop()
        }
        instance.clearVideoSurfaceView()
        isBuffering = false
    }

    internal fun onHostResumed() {
        if (isForeground || isReleased) return
        isForeground = true
        surfaceView?.let(instance::setVideoSurfaceView)
        if (error == null) request?.let(::prepareMedia)
    }

    fun setVideoSurfaceView(surfaceView: SurfaceView) {
        if (isReleased || this.surfaceView === surfaceView) return
        this.surfaceView = surfaceView
        if (isForeground) instance.setVideoSurfaceView(surfaceView)
    }

    private val onReadyListeners = mutableListOf<() -> Unit>()
    private val onErrorListeners = mutableListOf<() -> Unit>()
    private val onCutoffListeners = mutableListOf<() -> Unit>()

    fun onReady(listener: () -> Unit) {
        onReadyListeners.add(listener)
    }

    fun onError(listener: () -> Unit) {
        onErrorListeners.add(listener)
    }

    fun onCutoff(listener: () -> Unit) {
        onCutoffListeners.add(listener)
    }

    fun initialize() {
        instance.initialize()
        instance.onResolution { width, height ->
            if (!mediaAttached) return@onResolution
            val defaultAspectRatio = defaultAspectRatioProvider()

            if (defaultAspectRatio == null) {
                if (width > 0 && height > 0) aspectRatio = width.toFloat() / height
            } else {
                aspectRatio = defaultAspectRatio
            }
        }
        instance.onError { ex ->
            if (!mediaAttached) return@onError
            error = if (ex != null) "${ex.errorCodeName}(${ex.errorCode})"
            else null
            if (error != null) isBuffering = false

            if (error != null) onErrorListeners.forEach { it.invoke() }

        }
        instance.onReady { if (mediaAttached) { isBuffering = false; onReadyListeners.forEach { it.invoke() } } }
        instance.onBuffering { if (mediaAttached) { isBuffering = it; if (it) error = null } }
        instance.onMetadata { if (mediaAttached) metadata = it }
        instance.onCutoff { if (mediaAttached && playRequested) onCutoffListeners.forEach { it.invoke() } }
    }

    fun release() {
        if (isReleased) return
        captureProgress()
        mediaAttached = false
        isReleased = true
        surfaceView = null
        onReadyListeners.clear()
        onErrorListeners.clear()
        onCutoffListeners.clear()
        instance.release()
    }
}

@Composable
fun rememberPlaybackState(
    defaultAspectRatioProvider: () -> Float? = { null },
): PlaybackState {
    val context = LocalContext.current
    val lifecycleOwner = LocalLifecycleOwner.current
    val coroutineScope = rememberCoroutineScope()
    val state = remember {
        PlaybackState(
            PlayerBackendFactory.create(context, coroutineScope),
            defaultAspectRatioProvider = defaultAspectRatioProvider,
            initiallyForeground = lifecycleOwner.lifecycle.currentState.isAtLeast(Lifecycle.State.RESUMED),
        )
    }

    DisposableEffect(Unit) {
        state.initialize()

        onDispose {
            state.release()
        }
    }

    DisposableEffect(lifecycleOwner) {
        val observer = LifecycleEventObserver { _, event ->
            if (event == Lifecycle.Event.ON_RESUME) {
                state.onHostResumed()
            } else if (event == Lifecycle.Event.ON_STOP) {
                state.onHostStopped()
            }
        }

        lifecycleOwner.lifecycle.addObserver(observer)

        onDispose {
            lifecycleOwner.lifecycle.removeObserver(observer)
        }
    }

    return state
}
