package me.lsong.mytv.app

import android.app.ActivityManager
import android.content.Context

internal fun Context.isMemoryConstrained(): Boolean =
    getSystemService(ActivityManager::class.java)?.let { it.isLowRamDevice || it.memoryClass <= 128 } ?: false

internal data class PlaybackMemory(val constrained: Boolean, val heapMiB: Int)

internal fun Context.playbackMemory(): PlaybackMemory {
    val runtimeHeapMiB = (Runtime.getRuntime().maxMemory() / (1024 * 1024)).toInt()
    val manager = getSystemService(ActivityManager::class.java)
    val heapMiB = minOf(runtimeHeapMiB,manager?.memoryClass?.takeIf { it > 0 } ?: runtimeHeapMiB)
    val memory = ActivityManager.MemoryInfo()
    manager?.getMemoryInfo(memory)
    return PlaybackMemory(needsSmallPlaybackBuffer(manager?.isLowRamDevice == true,heapMiB,memory.totalMem),heapMiB)
}

internal fun needsSmallPlaybackBuffer(lowRam: Boolean, heapMiB: Int, physicalBytes: Long): Boolean =
    lowRam || heapMiB in 1..160 || physicalBytes in 1..(1024L * 1024 * 1024)
