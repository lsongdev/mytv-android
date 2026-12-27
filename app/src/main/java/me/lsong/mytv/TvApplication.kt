package me.lsong.mytv

import me.lsong.mytv.app.AppContainer
import me.lsong.mytv.app.isMemoryConstrained
import coil.ImageLoader
import coil.ImageLoaderFactory
import coil.memory.MemoryCache

import me.lsong.mytv.core.network.UnsafeTrustManager

import android.app.Application
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.launch
import me.lsong.mytv.data.remote.ConfigurationServer

class TvApplication : Application(), ImageLoaderFactory {
    override fun newImageLoader(): ImageLoader {
        val budget = resources.getInteger(if (isMemoryConstrained()) R.integer.image_cache_low_ram_mib else R.integer.image_cache_mib)
        return ImageLoader.Builder(this)
            .memoryCache { MemoryCache.Builder(this).maxSizeBytes(budget * 1024 * 1024).build() }
            .build()
    }

    private val applicationScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    override fun onCreate() {
        super.onCreate()
        UnsafeTrustManager.enableUnsafeTrustManager()
        AppContainer.initialize(applicationContext)
        AppContainer.startCatalogues()
        applicationScope.launch { ConfigurationServer.start(applicationContext) }
        applicationScope.launch { AppContainer.providerStorage.initialize() }
    }
}
