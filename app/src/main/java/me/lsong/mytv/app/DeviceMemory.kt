package me.lsong.mytv.app

import android.app.ActivityManager
import android.content.Context

internal fun Context.isMemoryConstrained(): Boolean =
    getSystemService(ActivityManager::class.java)?.let { it.isLowRamDevice || it.memoryClass <= 128 } ?: false

internal fun Context.needsSmallPlaybackBuffer(): Boolean {
    val manager = getSystemService(ActivityManager::class.java) ?: return false
    val memory = ActivityManager.MemoryInfo().also(manager::getMemoryInfo)
    return needsSmallPlaybackBuffer(manager.isLowRamDevice,manager.memoryClass,memory.totalMem)
}

internal fun needsSmallPlaybackBuffer(lowRam: Boolean, heapMiB: Int, physicalBytes: Long): Boolean =
    lowRam || heapMiB in 1..160 || physicalBytes in 1..(1024L * 1024 * 1024)
