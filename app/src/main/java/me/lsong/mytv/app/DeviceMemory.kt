package me.lsong.mytv.app

import android.app.ActivityManager
import android.content.Context

internal fun Context.isMemoryConstrained(): Boolean =
    getSystemService(ActivityManager::class.java)?.let { it.isLowRamDevice || it.memoryClass <= 128 } ?: false
