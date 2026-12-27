package me.lsong.mytv.playback.danmaku

import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.foundation.layout.fillMaxSize
import kotlinx.coroutines.delay
import me.lsong.mytv.playback.PlaybackState
import me.lsong.mytv.domain.video.VideoPlaybackSelection
import me.lsong.mytv.ui.danmaku.DanmakuViewModel

@Composable
fun PlaybackDanmakuLayer(player: PlaybackState, selection: VideoPlaybackSelection?, speed: Float,
    model: DanmakuViewModel, visible: Boolean, suspended: Boolean) {
    val state by model.state.collectAsState()
    var position by remember { mutableLongStateOf(0L) }
    LaunchedEffect(selection?.details?.work?.id, selection?.partId) { model.setVideo(selection) }
    val active = selection != null && state.preferences.enabled && player.isForeground
    LaunchedEffect(active,suspended) {
        if (active && suspended) { position = player.positionMs; model.advance(position) }
        if (active && !suspended) while (true) {
            position = player.positionMs
            model.advance(position)
            delay(250)
        }
    }
    if (active && visible) DanmakuOverlay(
        comments = state.comments, positionMs = position,
        isPlaying = !suspended && !player.isPaused, buffering = !suspended && player.isBuffering && !player.isPaused, speed = speed,
        visible = true, settings = state.preferences.rendering,
        areaFraction = state.preferences.area,
        datasetKey = model.datasetKey, clearSignal = state.renderRevision, modifier = Modifier.fillMaxSize(),
    )
}
