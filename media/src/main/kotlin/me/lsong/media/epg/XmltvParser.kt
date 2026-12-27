package me.lsong.media.epg

import java.io.InputStream
import java.io.StringReader
import java.text.SimpleDateFormat
import java.util.Locale
import java.util.TimeZone
import javax.xml.parsers.SAXParserFactory
import org.xml.sax.Attributes
import org.xml.sax.InputSource
import org.xml.sax.SAXException
import org.xml.sax.ext.DefaultHandler2

object XmltvParser {
    fun parse(text: String, window: EpgWindow? = null): EpgDocument =
        parse(InputSource(StringReader(text)),window)

    fun parse(input: InputStream, window: EpgWindow? = null): EpgDocument =
        parse(InputSource(input),window)

    private class ProgrammeRows(val id: String, val rows: MutableList<EpgProgramme> = mutableListOf())

    private fun parse(input: InputSource, window: EpgWindow?): EpgDocument {
        val titles = linkedMapOf<String,String>()
        val names = linkedMapOf<String,MutableList<String>>()
        val icons = linkedMapOf<String,String>()
        val programmes = linkedMapOf<String,ProgrammeRows>()
        // SAX callbacks are confined to this parse. Reuse formatters and common
        // timestamps instead of constructing two calendars for every programme.
        val utcFormat = SimpleDateFormat("yyyyMMddHHmmss",Locale.ROOT).apply { timeZone = TimeZone.getTimeZone("UTC"); isLenient = false }
        val zonedFormat = SimpleDateFormat("yyyyMMddHHmmss Z",Locale.ROOT).apply { timeZone = TimeZone.getTimeZone("UTC"); isLenient = false }
        val times = HashMap<String,Long>()
        val days = HashMap<String,Long>()
        val calendar = java.util.GregorianCalendar(TimeZone.getTimeZone("UTC"),Locale.ROOT).apply { isLenient = false }
        fun digits(raw: String, start: Int, count: Int): Int {
            var value = 0
            for (i in start until start+count) {
                val digit = raw[i] - '0'
                require(digit in 0..9)
                value = value*10+digit
            }
            return value
        }
        fun numericTime(raw: String): Long {
            val hour = digits(raw,8,2); val minute = digits(raw,10,2); val second = digits(raw,12,2)
            require(hour < 24 && minute < 60 && second < 60)
            val key = raw.substring(0,8)
            val midnight = days.getOrPut(key) {
                calendar.clear()
                calendar.set(digits(raw,0,4),digits(raw,4,2)-1,digits(raw,6,2),0,0,0)
                calendar.timeInMillis
            }
            val offset = if (raw.length == 14) 0 else {
                val zoneHour = digits(raw,16,2); val zoneMinute = digits(raw,18,2)
                require(zoneHour < 24 && zoneMinute < 60)
                (zoneHour*60+zoneMinute)*60_000L * (if (raw[15] == '+') 1 else -1)
            }
            if (days.size > 128) days.clear()
            return midnight+(hour*3600+minute*60+second)*1000L-offset
        }
        fun readTime(value: String?): Long {
            val raw = value?.trim().orEmpty()
            times[raw]?.let { return it }
            val numeric = raw.length == 14 || raw.length == 20 && raw[14] == ' ' && raw[15] in "+-"
            val result = runCatching {
                if (numeric) numericTime(raw) else (if (raw.length > 14) zonedFormat else utcFormat).parse(raw)?.time ?: 0
            }.getOrDefault(0)
            if (times.size >= 8192) times.clear()
            times[raw] = result
            return result
        }
        var channel = ""
        var programme: ProgrammeRows? = null
        var retainTitle = false
        var starts = 0L
        var ends = 0L
        var programmeTitle = ""
        var collecting = ""
        val buffer = StringBuilder()
        val handler = object : DefaultHandler2() {
            override fun startDTD(name: String?, publicId: String?, systemId: String?) {
                throw SAXException("XMLTV does not support DTD declarations")
            }

            override fun startElement(uri: String?, local: String?, name: String, attrs: Attributes) {
                when (name) {
                    "channel" -> { channel = attrs.getValue("id").orEmpty(); titles.putIfAbsent(channel,channel) }
                    "icon" -> if (channel.isNotBlank()) attrs.getValue("src")?.let { icons[channel] = it }
                    "programme" -> {
                        val id = attrs.getValue("channel").orEmpty()
                        starts = readTime(attrs.getValue("start"))
                        ends = readTime(attrs.getValue("stop"))
                        programme = if (id.isNotBlank() && starts > 0 && ends > starts)
                            programmes.getOrPut(id) { ProgrammeRows(id) } else null
                        retainTitle = programme != null && (window?.overlaps(starts,ends) != false)
                        programmeTitle = ""
                    }
                    "display-name" -> if (channel.isNotBlank()) collecting = name
                    "title" -> if (retainTitle) collecting = name
                }
            }

            override fun characters(chars: CharArray, start: Int, length: Int) {
                if (collecting.isNotEmpty()) buffer.append(chars,start,length)
            }

            override fun endElement(uri: String?, local: String?, name: String) {
                when (name) {
                    "display-name" -> if (collecting == name) {
                        val title = buffer.toString().trim()
                        if (titles[channel] == channel) titles[channel] = title
                        if (title.isNotBlank()) names.getOrPut(channel) { mutableListOf() }.add(title)
                    }
                    "title" -> if (collecting == name && programmeTitle.isBlank()) programmeTitle = buffer.toString().trim()
                    "channel" -> channel = ""
                    "programme" -> {
                        if (retainTitle) programme?.let { it.rows.add(EpgProgramme(it.id,programmeTitle,starts,ends)) }
                        programme = null
                        retainTitle = false
                    }
                }
                if (name == collecting) { collecting = ""; buffer.clear() }
            }
        }
        val factory = SAXParserFactory.newInstance()
        runCatching { factory.setFeature(javax.xml.XMLConstants.FEATURE_SECURE_PROCESSING, true) }
        val rejectsDoctype = runCatching { factory.setFeature("http://apache.org/xml/features/disallow-doctype-decl", true) }.isSuccess
        runCatching { factory.setFeature("http://apache.org/xml/features/nonvalidating/load-external-dtd", false) }
        runCatching { factory.setXIncludeAware(false) }
        runCatching { factory.setFeature("http://xml.org/sax/features/external-general-entities", false) }
        runCatching { factory.setFeature("http://xml.org/sax/features/external-parameter-entities", false) }
        val reader = factory.newSAXParser().xmlReader
        // Android SAX implementations may reject the Apache-specific flag.
        if (!rejectsDoctype) reader.setProperty("http://xml.org/sax/properties/lexical-handler",handler)
        reader.entityResolver = org.xml.sax.EntityResolver { _,_ -> throw SAXException("External XMLTV entities are disabled") }
        reader.contentHandler = handler
        reader.errorHandler = handler
        reader.parse(input)
        return EpgDocument((titles.keys + programmes.keys).map { id ->
            EpgChannel(id,titles[id] ?: id,programmes[id]?.rows.orEmpty().sortedBy { it.startsAt },names[id].orEmpty().distinct(),icons[id])
        })
    }
}
