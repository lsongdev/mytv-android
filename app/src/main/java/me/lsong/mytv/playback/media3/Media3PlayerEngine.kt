package me.lsong.mytv.playback.media3

import me.lsong.mytv.playback.PlayerEngine
import me.lsong.mytv.playback.TimeWindowRetryBudget

import me.lsong.mytv.domain.playback.PlaybackRequest

import android.content.Context
import android.net.Uri
import android.os.SystemClock
import android.util.Log
import android.view.SurfaceHolder
import android.view.SurfaceView
import androidx.annotation.OptIn
import androidx.media3.common.C
import androidx.media3.common.Format
import androidx.media3.common.MediaItem
import androidx.media3.common.Player
import androidx.media3.common.Tracks
import androidx.media3.common.Timeline
import androidx.media3.common.VideoSize
import androidx.media3.common.util.UnstableApi
import androidx.media3.common.util.Util
import androidx.media3.datasource.DefaultDataSource
import androidx.media3.datasource.DefaultHttpDataSource
import androidx.media3.exoplayer.DecoderReuseEvaluation
import androidx.media3.exoplayer.DecoderCounters
import androidx.media3.exoplayer.DefaultRenderersFactory
import androidx.media3.exoplayer.DefaultRenderersFactory.EXTENSION_RENDERER_MODE_ON
import androidx.media3.exoplayer.ExoPlayer
import androidx.media3.exoplayer.analytics.AnalyticsListener
import androidx.media3.exoplayer.hls.HlsMediaSource
import androidx.media3.exoplayer.rtsp.RtspMediaSource
import androidx.media3.exoplayer.source.ProgressiveMediaSource
import androidx.media3.exoplayer.util.EventLogger
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import me.lsong.mytv.app.playbackMemory
import me.lsong.mytv.data.preferences.AppPreferences
import androidx.media3.common.PlaybackException as Media3PlaybackException

@OptIn(UnstableApi::class)
class Media3PlayerEngine(
    private val context: Context,
    private val coroutineScope: CoroutineScope,
) : PlayerEngine(coroutineScope) {
    private val memory = context.playbackMemory()
    private val loadControl = PlaybackLoadControl(PlaybackBufferBudget(memory.constrained,memory.heapMiB))
    private val videoPlayer = ExoPlayer.Builder(
        context,
        DefaultRenderersFactory(context).setExtensionRendererMode(EXTENSION_RENDERER_MODE_ON)
            .setEnableDecoderFallback(true)
            .apply { if (AppPreferences.softwareDecode) setMediaCodecSelector(SoftwareFirstSelector) }
    ).setLoadControl(loadControl).build()

    private val contentTypeAttempts = mutableMapOf<Int, Boolean>()
    private val liveWindowRetries = TimeWindowRetryBudget(maxRetries = 1, windowMs = 60_000L)
    private var sampleJob: Job? = null
    private val frameWatchdog = VideoFrameWatchdog()
    private var lastCounters: DecoderCounters? = null
    private var surfaceView: SurfaceView? = null
    private var mediaGeneration = 0L
    private var preparedAt = 0L
    private var firstFrameReported = false
    private val surfaceCallback = object : SurfaceHolder.Callback {
        override fun surfaceCreated(holder: SurfaceHolder) = frameWatchdog.reset()
        override fun surfaceChanged(holder: SurfaceHolder, format: Int, width: Int, height: Int) = Unit
        override fun surfaceDestroyed(holder: SurfaceHolder) = frameWatchdog.reset()
    }
    private var request = PlaybackRequest("")

    @OptIn(UnstableApi::class)
    private fun prepare(uri: Uri, contentType: Int? = null) {
        stopSampling()
        mediaGeneration++
        preparedAt = SystemClock.elapsedRealtime()
        firstFrameReported = false
        val dataSourceFactory =
            DefaultDataSource.Factory(context, DefaultHttpDataSource.Factory().apply {
                setDefaultRequestProperties(request.headers)
                setConnectTimeoutMs(AppPreferences.videoPlayerLoadTimeout.toInt())
                setReadTimeoutMs(AppPreferences.videoPlayerLoadTimeout.toInt())
                setKeepPostFor302Redirects(true)
                setAllowCrossProtocolRedirects(true)
            })

        val mediaItem = MediaItem.Builder().setUri(uri).setMimeType(request.mimeType)
            .setMediaId(mediaGeneration.toString()).setTag(request.live).build()
        val mediaSource = when (val type = contentType ?: Util.inferContentTypeForUriAndMimeType(uri, request.mimeType)) {
            C.CONTENT_TYPE_HLS -> {
                HlsMediaSource.Factory(dataSourceFactory).setLoadErrorHandlingPolicy(PlaybackLoadErrorPolicy).createMediaSource(mediaItem)
            }

            C.CONTENT_TYPE_RTSP -> {
                RtspMediaSource.Factory().createMediaSource(mediaItem)
            }

            C.CONTENT_TYPE_OTHER -> {
                ProgressiveMediaSource.Factory(dataSourceFactory)
                    .setContinueLoadingCheckIntervalBytes(512 * 1024)
                    .setLoadErrorHandlingPolicy(PlaybackLoadErrorPolicy)
                    .createMediaSource(mediaItem)
            }

            else -> {
                triggerError(
                    PlaybackException.UNSUPPORTED_TYPE.copy(
                        errorCodeName = "${PlaybackException.UNSUPPORTED_TYPE.message}_$type"
                    )
                )
                null
            }
        }

        if (mediaSource != null) {
            contentTypeAttempts[contentType ?: Util.inferContentTypeForUriAndMimeType(uri, request.mimeType)] = true
            videoPlayer.playWhenReady = request.playWhenReady
            videoPlayer.setMediaSource(mediaSource)
            if (request.live) videoPlayer.seekToDefaultPosition() else videoPlayer.seekTo(request.startPositionMs)
            videoPlayer.prepare()
            triggerPrepared()
            startSampling()
        }
    }

    private val playerListener = object : Player.Listener {
        override fun onVideoSizeChanged(videoSize: VideoSize) {
            triggerResolution(videoSize.width, videoSize.height)
        }

        override fun onPlayerError(ex: Media3PlaybackException) {
            if (request.uri.isEmpty()) return
            stopSampling()
            // 如果是直播加载位置错误，尝试重新播放
            if (ex.errorCode == Media3PlaybackException.ERROR_CODE_BEHIND_LIVE_WINDOW &&
                request.live && liveWindowRetries.tryAcquire()) {
                // A single bounded refresh handles stale HLS windows; repeated
                // failures must advance to the next resource instead of looping.
                triggerPrepared()
                videoPlayer.seekToDefaultPosition()
                videoPlayer.prepare()
                startSampling()
            } else if (ex.errorCode == Media3PlaybackException.ERROR_CODE_BEHIND_LIVE_WINDOW) {
                triggerError(PlaybackException(ex.errorCodeName, ex.errorCode))
            }
            // 当解析容器不支持时，尝试使用其他解析容器
            else if (ex.errorCode == Media3PlaybackException.ERROR_CODE_PARSING_CONTAINER_UNSUPPORTED) {
                val uri = videoPlayer.currentMediaItem?.localConfiguration?.uri
                if (uri != null) {
                    if (contentTypeAttempts[C.CONTENT_TYPE_HLS] != true) {
                        prepare(uri, C.CONTENT_TYPE_HLS)
                    } else if (contentTypeAttempts[C.CONTENT_TYPE_OTHER] != true) {
                        prepare(uri, C.CONTENT_TYPE_OTHER)
                    } else {
                        triggerError(PlaybackException.UNSUPPORTED_TYPE)
                    }
                }
            } else {
                val overBudget = generateSequence(ex.cause) { it.cause }.any { it is PlaybackBufferLimitExceeded }
                if (overBudget) logSample("buffer-limit")
                triggerError(PlaybackException(if (overBudget) "PLAYBACK_BUFFER_LIMIT" else ex.errorCodeName,ex.errorCode))
            }
        }

        override fun onPlaybackStateChanged(playbackState: Int) {
            if (request.uri.isEmpty()) return
            if (playbackState == Player.STATE_READY) triggerReady()
            triggerBuffering(playbackState == Player.STATE_BUFFERING)
        }

        override fun onIsPlayingChanged(isPlaying: Boolean) {
            if (isPlaying) startSampling()
            else {
                frameWatchdog.reset()
                triggerCurrentPosition(-1,false)
            }
        }

        override fun onTracksChanged(tracks: Tracks) = frameWatchdog.reset()

        override fun onPositionDiscontinuity(oldPosition: Player.PositionInfo,newPosition: Player.PositionInfo,reason: Int) =
            frameWatchdog.reset()
    }

    private fun startSampling() {
        if (sampleJob?.isActive == true || !request.playWhenReady || request.uri.isEmpty()) return
        sampleJob = coroutineScope.launch {
            var lastLog = SystemClock.elapsedRealtime()
            while (true) {
                val now = SystemClock.elapsedRealtime()
                val position = videoPlayer.currentPosition
                val playing = videoPlayer.isPlaying
                val counters = videoPlayer.videoDecoderCounters
                if (lastCounters !== counters) {
                    lastCounters = counters
                    frameWatchdog.reset()
                }
                counters?.ensureUpdated()
                val view = surfaceView
                val expected = playing && videoPlayer.playbackState == Player.STATE_READY &&
                    videoPlayer.currentTracks.isTypeSelected(C.TRACK_TYPE_VIDEO) &&
                    view?.isShown == true && view.isAttachedToWindow && view.holder.surface.isValid
                val stalled = frameWatchdog.sample(if (expected && counters != null) VideoFrameWatchdog.Sample(
                    now,position,counters.renderedOutputBufferCount,counters.queuedInputBufferCount,counters.droppedBufferCount,
                    loadControl.allocatedBytes >= loadControl.budget.targetBytes(request.live) && videoPlayer.totalBufferedDuration < 500,
                ) else null)
                if (stalled) {
                    logSample("video-stall")
                    triggerCutoff()
                    return@launch
                }
                triggerCurrentPosition(position,playing)
                if (now - lastLog >= 15_000) {
                    logSample("sample")
                    lastLog = now
                }
                if (videoPlayer.playbackState == Player.STATE_ENDED) return@launch
                delay(1000)
            }
        }
    }

    private fun stopSampling() {
        sampleJob?.cancel()
        sampleJob = null
        lastCounters = null
        frameWatchdog.reset()
    }

    private fun logSample(event: String) {
        val counters = videoPlayer.videoDecoderCounters
        counters?.ensureUpdated()
        Log.i("MyTVPlayback","event=$event live=${request.live} " +
            "constrained=${loadControl.budget.constrained} positionMs=${videoPlayer.currentPosition} " +
            "bufferedMs=${videoPlayer.totalBufferedDuration} bytes=${loadControl.allocatedBytes} " +
            "peakBytes=${loadControl.peakAllocatedBytes} targetBytes=${loadControl.budget.targetBytes(request.live)} " +
            "rendered=${counters?.renderedOutputBufferCount ?: 0} queued=${counters?.queuedInputBufferCount ?: 0} " +
            "dropped=${counters?.droppedBufferCount ?: 0} buffering=${videoPlayer.playbackState == Player.STATE_BUFFERING} " +
            "playing=${videoPlayer.isPlaying}")
    }

    private val metadataListener = @UnstableApi object : AnalyticsListener {
        override fun onRenderedFirstFrame(eventTime: AnalyticsListener.EventTime, output: Any, renderTimeMs: Long) {
            if (request.uri.isEmpty() || firstFrameReported || renderTimeMs < preparedAt ||
                eventTime.windowIndex !in 0 until eventTime.timeline.windowCount ||
                eventTime.timeline.getWindow(eventTime.windowIndex,Timeline.Window())
                    .mediaItem.mediaId != mediaGeneration.toString()) return
            firstFrameReported = true
            frameWatchdog.reset()
            logSample("first-frame-${renderTimeMs - preparedAt}ms")
        }

        override fun onVideoInputFormatChanged(
            eventTime: AnalyticsListener.EventTime,
            format: Format,
            decoderReuseEvaluation: DecoderReuseEvaluation?,
        ) {
            frameWatchdog.reset()
            metadata = metadata.copy(
                videoMimeType = format.sampleMimeType ?: "",
                videoWidth = format.width,
                videoHeight = format.height,
                videoColor = format.colorInfo?.toLogString() ?: "",
                // TODO 帧率、比特率目前是从tag中获取，有的返回空，后续需要实时计算
                videoFrameRate = format.frameRate,
                videoBitrate = format.bitrate,
            )
            triggerMetadata(metadata)
        }

        override fun onVideoDecoderInitialized(
            eventTime: AnalyticsListener.EventTime,
            decoderName: String,
            initializedTimestampMs: Long,
            initializationDurationMs: Long,
        ) {
            metadata = metadata.copy(videoDecoder = decoderName)
            triggerMetadata(metadata)
        }

        override fun onAudioInputFormatChanged(
            eventTime: AnalyticsListener.EventTime,
            format: Format,
            decoderReuseEvaluation: DecoderReuseEvaluation?,
        ) {
            metadata = metadata.copy(
                audioMimeType = format.sampleMimeType ?: "",
                audioChannels = format.channelCount,
                audioSampleRate = format.sampleRate,
            )
            triggerMetadata(metadata)
        }

        override fun onAudioDecoderInitialized(
            eventTime: AnalyticsListener.EventTime,
            decoderName: String,
            initializedTimestampMs: Long,
            initializationDurationMs: Long,
        ) {
            metadata = metadata.copy(audioDecoder = decoderName)
            triggerMetadata(metadata)
        }
    }

    private val eventLogger = EventLogger()

    override fun initialize() {
        super.initialize()
        videoPlayer.addListener(playerListener)
        videoPlayer.addAnalyticsListener(metadataListener)
        if (AppPreferences.debugShowVideoPlayerMetadata) videoPlayer.addAnalyticsListener(eventLogger)
    }

    override fun stop() {
        super.stop()
        request = PlaybackRequest("")
        stopSampling()
        videoPlayer.pause()
        videoPlayer.stop()
        videoPlayer.clearMediaItems()
    }

    override fun clearVideoSurfaceView() {
        surfaceView?.holder?.removeCallback(surfaceCallback)
        surfaceView = null
        frameWatchdog.reset()
        videoPlayer.setVideoSurfaceView(null)
    }

    override fun release() {
        videoPlayer.removeListener(playerListener)
        videoPlayer.removeAnalyticsListener(metadataListener)
        videoPlayer.removeAnalyticsListener(eventLogger)
        stopSampling()
        surfaceView?.holder?.removeCallback(surfaceCallback)
        surfaceView = null
        videoPlayer.release()
        super.release()
    }

    @UnstableApi
    override fun prepare(request: PlaybackRequest) {
        resetMonitoring()
        liveWindowRetries.reset()
        this.request = request
        contentTypeAttempts.clear()
        prepare(Uri.parse(request.uri))
    }

    override var speed: Float
        get() = videoPlayer.playbackParameters.speed
        set(value) { videoPlayer.setPlaybackSpeed(value) }

    override val positionMs: Long get() = videoPlayer.currentPosition
    override val durationMs: Long get() = videoPlayer.duration.coerceAtLeast(0)
    override fun seekTo(positionMs: Long) {
        frameWatchdog.reset()
        videoPlayer.seekTo(positionMs.coerceAtLeast(0))
        startSampling()
    }

    override fun play() {
        request = request.copy(playWhenReady = true)
        triggerResumed()
        videoPlayer.play()
        startSampling()
    }

    override fun pause() {
        request = request.copy(playWhenReady = false)
        triggerPaused()
        stopSampling()
        videoPlayer.pause()
    }

    override fun setVideoSurfaceView(surfaceView: SurfaceView) {
        this.surfaceView?.holder?.removeCallback(surfaceCallback)
        this.surfaceView = surfaceView
        surfaceView.holder.addCallback(surfaceCallback)
        frameWatchdog.reset()
        videoPlayer.setVideoSurfaceView(surfaceView)
    }
}
