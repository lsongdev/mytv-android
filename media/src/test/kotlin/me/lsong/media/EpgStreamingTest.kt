package me.lsong.media

import com.sun.management.ThreadMXBean
import java.io.ByteArrayOutputStream
import java.lang.management.ManagementFactory
import java.nio.file.Files
import java.time.Instant
import java.time.ZoneOffset
import java.time.format.DateTimeFormatter
import me.lsong.media.epg.EpgDocument
import me.lsong.media.epg.EpgWindow
import me.lsong.media.epg.XmltvParser
import org.junit.Assert.assertEquals
import org.junit.Test
import kotlin.system.measureNanoTime

class EpgStreamingTest {
    @Test fun largeSyntheticGuideMatchesFilteringAfterParsing() {
        val file = Files.createTempFile("mytv-xmltv-", ".xml").toFile()
        try {
            val first = Instant.parse("2026-11-13T00:00:00Z")
            val format = DateTimeFormatter.ofPattern("yyyyMMddHHmmss").withZone(ZoneOffset.UTC)
            val times = (0..672).map { format.format(first.plusSeconds(it * 1800L)) }
            val title = "合成节目节目 TVGuide"
            file.bufferedWriter().use { writer ->
                writer.appendLine("<tv>")
                repeat(500) { channel ->
                    writer.appendLine("""<channel id="ch$channel"><display-name>Channel $channel</display-name></channel>""")
                }
                repeat(500) { channel -> repeat(672) { slot ->
                    val suffix = if (channel * 672 + slot < 207_080) "!" else ""
                    writer.appendLine("""<programme channel="ch$channel" start="${times[slot]}" stop="${times[slot+1]}"><title>$title$suffix</title></programme>""")
                } }
                writer.appendLine("</tv>")
            }
            assertEquals(42_504_451L,file.length())
            val window = EpgWindow(first.toEpochMilli() + 6 * 86_400_000L,first.toEpochMilli() + 10 * 86_400_000L)
            val legacy = measure("buffer then filter") {
                val bytes = file.readBytes()
                val copy = ByteArrayOutputStream().apply { write(bytes) }
                val full = XmltvParser.parse(copy.toString("UTF-8"))
                assertEquals(336_000,full.channels.sumOf { it.programmes.size })
                full.copy(channels = full.channels.map { channel ->
                    channel.copy(programmes = channel.programmes.filter { it.startsAt < window.endsAt && it.endsAt > window.startsAt })
                })
            }
            val streaming = measure("stream and filter") { file.inputStream().use { XmltvParser.parse(it,window) } }
            println("XMLTV fixture: ${file.length()} bytes")
            assertEquals(96_000,streaming.channels.sumOf { it.programmes.size })
            assertEquals(legacy,streaming)
        } finally { file.delete() }
    }

    private fun measure(name: String, parse: () -> EpgDocument): EpgDocument {
        val bean = (ManagementFactory.getThreadMXBean() as? ThreadMXBean)?.takeIf { it.isThreadAllocatedMemoryEnabled }
        val thread = Thread.currentThread().id
        val before = bean?.getThreadAllocatedBytes(thread)
        lateinit var document: EpgDocument
        val nanos = measureNanoTime { document = parse() }
        val allocated = before?.let { bean.getThreadAllocatedBytes(thread) - it }
        println("$name: ${nanos / 1_000_000} ms, ${allocated ?: "unavailable"} bytes allocated")
        return document
    }
}
