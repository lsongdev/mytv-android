package me.lsong.mytv.playback.mpv

import me.lsong.mytv.playback.PlayerEngine

import me.lsong.mytv.domain.playback.PlaybackRequest

import android.content.Context
import android.os.Handler
import android.os.Looper
import android.view.SurfaceHolder
import android.view.SurfaceView
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableLongStateOf
import androidx.compose.runtime.setValue
import dev.jdtech.mpv.MPVLib
import me.lsong.mytv.app.isMemoryConstrained
import me.lsong.mytv.data.preferences.AppPreferences
import kotlinx.coroutines.CoroutineScope

/**
 * 基于 libmpv 的 VideoPlayer 实现。仅在 API>=26 由 PlayerFactory 构造。
 * 状态通过 MPVLib 属性观察回调（工作线程）切回主线程更新。
 *
 * 注：libmpv 1.0.0（dev.jdtech.mpv）为实例式 API——`MPVLib.create(ctx)` 返回实例，
 * 其余 init/destroy/attachSurface/command/setOptionString/observeProperty/addObserver 等均为实例方法；
 * 格式/事件常量在嵌套对象 `MPVLib.MpvFormat` / `MPVLib.MpvEvent` 中。
 */
@androidx.annotation.RequiresApi(26)
class MpvPlayerEngine(
    context: Context,
    scope: CoroutineScope,
) : PlayerEngine(scope), MPVLib.EventObserver {

    private val mpv: MPVLib = MPVLib.create(context)!!

    private val main = Handler(Looper.getMainLooper())
    private val constrained = context.isMemoryConstrained()
    private var pendingRequest: PlaybackRequest? = null
    private var surfaceAttached = false
    @Volatile private var released = false

    private var fileActive = false
    private var pendingStopEndFiles = 0

    override var positionMs by mutableLongStateOf(0L); private set
    override var durationMs by mutableLongStateOf(0L); private set
    private var isPlaying = false
    private var hasStarted = false
    override var speed: Float = 1f
        set(value) {
            field = value
            if (!released) mpv.setPropertyString("speed", value.toString())
        }

    init {
        mpv.setOptionString("vo", "gpu")
        mpv.setOptionString("gpu-context", "android")
        mpv.setOptionString("tls-verify", "no")
        mpv.setOptionString("ytdl", "no")
        when (AppPreferences.softwareDecode) {
            false -> {
                mpv.setOptionString("hwdec", "mediacodec,mediacodec-copy")
                mpv.setOptionString("hwdec-codecs", "h264,hevc,vp9,av1")
            }
            true -> mpv.setOptionString("hwdec", "no")
        }

        mpv.setOptionString("cache", "yes")
        mpv.setOptionString("demuxer-readahead-secs", "30")
        mpv.setOptionString(
            "stream-lavf-o",
            "reconnect=1,reconnect_streamed=1,reconnect_on_network_error=1,reconnect_delay_max=2",
        )

        mpv.init()
        mpv.observeProperty("time-pos", MPVLib.MpvFormat.MPV_FORMAT_DOUBLE)
        mpv.observeProperty("duration", MPVLib.MpvFormat.MPV_FORMAT_DOUBLE)
        mpv.observeProperty("pause", MPVLib.MpvFormat.MPV_FORMAT_FLAG)
        mpv.observeProperty("paused-for-cache", MPVLib.MpvFormat.MPV_FORMAT_FLAG)
        mpv.addObserver(this)
    }

    override fun prepare(request: PlaybackRequest) {
        resetMonitoring()
        hasStarted = false
        positionMs = request.startPositionMs
        durationMs = 0
        pendingRequest = request
        loadPending()
    }

    private fun loadPending() {
        val request = pendingRequest ?: return
        if (!surfaceAttached) return
        pendingRequest = null
        if (fileActive) pendingStopEndFiles++
        fileActive = true
        triggerPrepared()
        val url = if (request.uri.startsWith("file:")) android.net.Uri.parse(request.uri).path ?: request.uri else request.uri
        mpv.setPropertyString("http-header-fields", request.headers.entries.joinToString(",") { "${it.key}: ${it.value}" })
        val forwardMiB = if (request.live) { if (constrained) 32 else 48 } else { if (constrained) 48 else 64 }
        val backMiB = if (request.live) 8 else if (constrained) 12 else 16
        val options = mutableListOf("demuxer-max-bytes=${forwardMiB}MiB","demuxer-max-back-bytes=${backMiB}MiB")
        if (request.live) options += "cache-secs=${if (constrained) 30 else 45}"
        if (request.startPositionMs > 0 && !request.live) options += "start=${request.startPositionMs / 1000.0}"
        mpv.setPropertyString("pause",if (request.playWhenReady) "no" else "yes")
        mpv.command(arrayOf("loadfile",url,"replace","-1",options.joinToString(",")))
    }

    override fun seekTo(positionMs: Long) {
        val target = positionMs.coerceAtLeast(0)
        this.positionMs = target
        pendingRequest?.let { pendingRequest = it.copy(startPositionMs = target); return }
        mpv.command(arrayOf("seek",(target / 1000.0).toString(),"absolute"))
    }

    override fun setDisplayAspectRatio(ratio: Float?) {
        if (!released) mpv.setPropertyString("video-aspect-override",ratio?.toString() ?: "no")
    }

    override fun play() {
        triggerResumed()
        pendingRequest = pendingRequest?.copy(playWhenReady = true)
        if (!released) mpv.setPropertyString("pause","no")
    }

    override fun pause() {
        triggerPaused()
        pendingRequest = pendingRequest?.copy(playWhenReady = false)
        if (!released) mpv.setPropertyString("pause","yes")
    }

    override fun stop() {
        super.stop()
        pendingRequest = null
        isPlaying = false
        if (fileActive) {
            fileActive = false
            pendingStopEndFiles++
            mpv.command(arrayOf("stop"))
        }
    }

    override fun release() {
        if (released) return
        released = true
        clearVideoSurfaceView()
        mpv.removeObserver(this)
        main.removeCallbacksAndMessages(null)
        super.release()
        val player = mpv
        Thread({
            try { player.command(arrayOf("stop")); player.destroy() } catch (_: Throwable) {}
        }, "mpv-release").start()
    }

    override fun eventProperty(property: String) {}
    override fun eventProperty(property: String, value: Long) {}
    override fun eventProperty(property: String, value: Boolean) {
        main.post {
            if (released) return@post
            when (property) {
                "pause" -> isPlaying = !value
                "paused-for-cache" -> if (fileActive && pendingStopEndFiles == 0) triggerBuffering(value)
            }
        }
    }
    override fun eventProperty(property: String, value: Double) {
        main.post {
            if (released || !fileActive || pendingRequest != null || pendingStopEndFiles > 0) return@post
            when (property) {
                "time-pos" -> {
                    if (hasStarted || value > 0) positionMs = (value * 1000).toLong().coerceAtLeast(0)
                    if (!hasStarted && value > 0) { hasStarted = true; triggerReady() }
                    triggerCurrentPosition(positionMs,isPlaying)
                }
                "duration" -> durationMs = (value * 1000).toLong().coerceAtLeast(0)
            }
        }
    }
    override fun eventProperty(property: String, value: String) {}
    override fun event(eventId: Int) {
        // Position can stay at zero (or be unavailable) for live streams.
        // mpv's playback-restart event is a better initial readiness signal.
        if (eventId == MPVLib.MpvEvent.MPV_EVENT_PLAYBACK_RESTART) main.post {
            if (!released && fileActive && pendingRequest == null && !hasStarted) {
                // A completed start also clears counts for replacements skipped by mpv.
                pendingStopEndFiles = 0
                hasStarted = true
                triggerReady()
            }
        }
        if (eventId == MPVLib.MpvEvent.MPV_EVENT_END_FILE) main.post {
            if (released) return@post
            if (pendingStopEndFiles > 0) { pendingStopEndFiles--; return@post }
            if (!fileActive) return@post
            fileActive = false
            if (!hasStarted) triggerError(PlaybackException("MPV_LOAD_FAILED", 10004))
        }
    }

    private var attachedView: SurfaceView? = null
    private val surfaceCallback = object : SurfaceHolder.Callback {
        override fun surfaceCreated(holder: SurfaceHolder) {
            if (released || surfaceAttached || holder !== attachedView?.holder || !holder.surface.isValid) return
            mpv.attachSurface(holder.surface)
            mpv.setOptionString("force-window","yes")
            mpv.setPropertyString("vo","gpu")
            surfaceAttached = true
            val frame = holder.surfaceFrame
            if (frame.width() > 0 && frame.height() > 0) setSurfaceSize(frame.width(),frame.height())
            loadPending()
        }

        override fun surfaceChanged(holder: SurfaceHolder, format: Int, width: Int, height: Int) {
            if (!released && holder === attachedView?.holder) setSurfaceSize(width,height)
        }

        override fun surfaceDestroyed(holder: SurfaceHolder) {
            if (!released && holder === attachedView?.holder) detachSurface()
        }
    }

    private fun setSurfaceSize(width: Int,height: Int) {
        mpv.setPropertyString("android-surface-size","${width}x$height")
    }

    private fun detachSurface() {
        if (!surfaceAttached) return
        surfaceAttached = false
        mpv.setPropertyString("vo","null")
        mpv.setOptionString("force-window","no")
        mpv.detachSurface()
    }

    override fun clearVideoSurfaceView() {
        attachedView?.holder?.removeCallback(surfaceCallback)
        attachedView = null
        detachSurface()
    }

    override fun setVideoSurfaceView(surfaceView: SurfaceView) {
        if (released || attachedView === surfaceView) return
        clearVideoSurfaceView()
        attachedView = surfaceView
        surfaceView.holder.addCallback(surfaceCallback)
        surfaceCallback.surfaceCreated(surfaceView.holder)
    }
}
