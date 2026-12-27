package me.lsong.media.epg

import me.lsong.media.http.MediaEndpoint
import me.lsong.media.http.MediaHttpClient

class EpgClient(private val http: MediaHttpClient = MediaHttpClient(maxResponseBytes = 64_000_000)) {
    suspend fun fetch(endpoint: MediaEndpoint, window: EpgWindow? = null): EpgDocument =
        http.readBody(endpoint) { XmltvParser.parse(it,window) }
}
