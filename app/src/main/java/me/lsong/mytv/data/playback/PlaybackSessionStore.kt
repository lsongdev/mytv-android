package me.lsong.mytv.data.playback

import android.content.SharedPreferences
import kotlinx.coroutines.*
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.serialization.Serializable
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import me.lsong.mytv.domain.live.LiveChannel
import me.lsong.mytv.domain.playback.PlaybackResource
import me.lsong.mytv.domain.provider.ProviderConfig
import me.lsong.mytv.domain.video.*

@Serializable
data class SavedLiveChannel(val id: String, val name: String, val title: String, val resources: List<PlaybackResource>) {
    fun toChannel() = LiveChannel(id = id,name = name,title = title,resources = resources)
}
@Serializable
data class PlaybackSession(
    val live: SavedLiveChannel? = null, val video: VideoPlaybackSelection? = null,
    val resourceId: String? = null, val positionMs: Long = 0, val durationMs: Long = 0,
    val paused: Boolean = false, val speed: Float = 1f,
) {
    fun isValid(): Boolean = runCatching {
        when {
            video != null && live == null -> video.details.work.variants.isNotEmpty() && video.part.resources.isNotEmpty() && video.resource.uri.isNotBlank()
            live != null && video == null -> live.id.isNotBlank() && live.resources.isNotEmpty() && live.resources.all { it.uri.isNotBlank() }
            else -> false
        }
    }.getOrDefault(false)
    /** Restore only resources belonging to still-enabled providers. Expired URLs can fail over. */
    fun available(providers: List<ProviderConfig>): PlaybackSession? {
        if (!isValid()) return null
        val enabled = providers.filter { it.isEnabled }.map { it.id }.toSet()
        video?.let { selection ->
            val resources = selection.part.resources.filter { it.origin.providerId in enabled }
            if (resources.isEmpty()) return null
            val resource = resources.firstOrNull { it.id == selection.resourceId } ?: resources.first()
            return copy(video = selection.copy(details = selection.details.copy(parts = listOf(selection.part.copy(resources = resources))),resourceId = resource.id))
        }
        live?.let { channel ->
            val resources = channel.resources.filter { it.origin.providerId in enabled }
            if (resources.isEmpty()) return null
            return copy(live = channel.copy(resources = resources),resourceId = resources.firstOrNull { it.id == resourceId }?.id ?: resources.first().id)
        }
        return null
    }
}

@Serializable
private data class PlaybackProgress(val positionMs: Long, val durationMs: Long, val paused: Boolean, val speed: Float) {
    constructor(session: PlaybackSession) : this(session.positionMs,session.durationMs,session.paused,session.speed)
    fun applyTo(session: PlaybackSession) = session.copy(positionMs = positionMs,durationMs = durationMs,paused = paused,speed = speed)
}

/** Application-scoped writes survive a composition/activity disposal. */
class PlaybackSessionStore(private val preferences: SharedPreferences) {
    private val json = Json { ignoreUnknownKeys = true }
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val mutex = Mutex()
    private val completed = CompletableDeferred(Unit)
    private var sequence = 0L
    private var writtenSequence = 0L
    private var savedContent: Content? = null
    private var savedSession: PlaybackSession? = null
    private var submitted: Submission? = null
    @Volatile private var latest: PlaybackSession? = null

    private class Content(session: PlaybackSession) {
        private val live = session.live
        private val video = session.video?.let { java.lang.ref.WeakReference(it) }
        private val resourceId = session.resourceId

        fun matches(session: PlaybackSession) = live == session.live && resourceId == session.resourceId &&
            (if (video == null) session.video == null else session.video != null && video.get() === session.video)
    }

    private data class Submission(val content: Content, val progress: PlaybackProgress, val job: Job)

    suspend fun load(): PlaybackSession? = withContext(Dispatchers.IO) {
        latest?.takeIf { it.isValid() }?.let { return@withContext it }
        runCatching {
            val values = preferences.all
            val base = (values[KEY] as? String)?.takeIf { it.length <= 512_000 }
                ?.let { json.decodeFromString<PlaybackSession>(it).takeIf(PlaybackSession::isValid) }
                ?: return@runCatching null
            val progress = (values[PROGRESS_KEY] as? String)?.takeIf { it.length <= 256 }
                ?.let { runCatching { json.decodeFromString<PlaybackProgress>(it) }.getOrNull() }
            progress?.applyTo(base) ?: base
        }.getOrNull()
    }

    @Synchronized fun save(session: PlaybackSession): Job {
        if (!session.isValid()) return completed
        val content = submitted?.content?.takeIf { it.matches(session) } ?: Content(session)
        val progress = PlaybackProgress(session)
        submitted?.takeIf { it.content === content && it.progress == progress }?.let { return it.job }
        latest = session
        val revision = ++sequence
        val job = scope.launch(start = CoroutineStart.LAZY) { mutex.withLock {
            if (revision <= writtenSequence) return@withLock
            val base = savedSession?.takeIf { savedContent?.matches(session) == true }
            val compact = if (base == null) compact(session) else progress.applyTo(base)
            val saved = if (base == null) {
                val text = json.encodeToString(compact)
                text.toByteArray(Charsets.UTF_8).size <= 512_000 &&
                    preferences.edit().putString(KEY,text).remove(PROGRESS_KEY).commit()
            } else {
                preferences.edit().putString(PROGRESS_KEY,json.encodeToString(progress)).commit()
            }
            if (saved) {
                savedContent = content
                savedSession = compact
                writtenSequence = revision
            }
            synchronized(this@PlaybackSessionStore) {
                if (revision == sequence) {
                    latest = compact
                    if (!saved) submitted = null
                }
            }
        } }
        submitted = Submission(content,progress,job)
        job.start()
        return job
    }

    private fun compact(session: PlaybackSession) = session.copy(video = session.video?.let { selected ->
        selected.copy(details = VideoDetails(
            selected.details.work.copy(variants = selected.details.work.variants.take(8).map {
                it.copy(lines = emptyList(),summary = it.summary.take(4000))
            }),
            listOf(selected.part.copy(resources = (listOf(selected.resource) + selected.part.resources).distinctBy { it.id }.take(64))),
        ))
    })

    companion object {
        private const val KEY = "PLAYBACK_SESSION_V1"
        private const val PROGRESS_KEY = "PLAYBACK_PROGRESS_V1"
    }
}
