package me.lsong.mytv.domain.danmaku

import me.lsong.media.danmaku.DanmakuComment
import java.text.Normalizer
import java.util.Locale

data class DanmakuSourceBatch(val providerId: String, val offsetMs: Long, val comments: List<DanmakuComment>)

/** Offsets enter the video timeline exactly once, before cross-provider deduplication. */
fun mergeDanmakuSources(sources: List<DanmakuSourceBatch>, positionMs: Long): List<DanmakuComment> {
    data class Entry(val provider: String, val comment: DanmakuComment)
    val entries = sources.flatMap { source -> source.comments.asSequence()
        .filter { it.timeMs + source.offsetMs in maxOf(0,positionMs - 15_000)..(positionMs + 600_000) }
        .map { if (source.offsetMs == 0L) it else it.copy(timeMs = it.timeMs + source.offsetMs) }
        .sortedBy { it.timeMs }.take(12_000).map { Entry(source.providerId,it) }.toList()
    }.sortedBy { it.comment.timeMs }
    val recent = mutableMapOf<Pair<Int,String>,Pair<Long,String>>()
    return buildList {
        for ((provider,comment) in entries) {
            val text = Normalizer.normalize(comment.content,Normalizer.Form.NFKC).trim().lowercase(Locale.ROOT).replace(whitespace," ")
            if (text.isEmpty()) continue
            val key = comment.mode to text
            val previous = recent[key]
            if (previous != null && previous.second != provider && comment.timeMs - previous.first <= 1_000) continue
            recent[key] = comment.timeMs to provider
            add(comment)
            if (size == 24_000) break
        }
    }
}
private val whitespace = Regex("\\s+")

private const val MAX_WINDOW_ROWS = 36_000
private const val MAX_WINDOW_BYTES = 12 * 1024 * 1024L
private const val WINDOWS_PER_SOURCE = 3

/** Share the raw-window budget among enabled sources, sampling dense windows across their full duration. */
internal fun boundDanmakuWindow(comments: List<DanmakuComment>, enabledSources: Int): List<DanmakuComment> {
    val windows = enabledSources.coerceAtLeast(1) * WINDOWS_PER_SOURCE
    val rowLimit = MAX_WINDOW_ROWS / windows
    val byteLimit = MAX_WINDOW_BYTES / windows
    val weight = comments.sumOf { commentWeight(it) }
    if (comments.size <= rowLimit && weight <= byteLimit) return comments

    val sorted = comments.sortedBy { it.timeMs }
    val count = minOf(rowLimit,(sorted.size * byteLimit / weight).toInt().coerceAtLeast(1))
    return buildList {
        var remaining = byteLimit
        repeat(count) { index ->
            val comment = sorted[(index.toLong() * sorted.size / count).toInt()]
            val bytes = commentWeight(comment)
            if (bytes <= remaining) {
                add(comment)
                remaining -= bytes
            }
        }
    }
}

private fun commentWeight(comment: DanmakuComment) = 96 + 2L * comment.content.length
