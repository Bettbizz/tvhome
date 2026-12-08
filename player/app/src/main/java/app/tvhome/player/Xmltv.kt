package app.tvhome.player

import android.util.Xml
import org.xmlpull.v1.XmlPullParser
import java.io.InputStream
import java.util.Calendar
import java.util.TimeZone

/**
 * Streaming XMLTV reader. Guide files are often 50-100 MB, so this never builds a DOM
 * and it throws away everything older than [keepFrom].
 */
object Xmltv {

    fun parse(input: InputStream, wanted: Set<String>, keepFrom: Long): Map<String, List<Programme>> {
        val out = HashMap<String, MutableList<Programme>>()
        val parser = Xml.newPullParser()
        parser.setFeature(XmlPullParser.FEATURE_PROCESS_NAMESPACES, false)
        parser.setInput(input, null)

        var channelId: String? = null
        var start = 0L
        var stop = 0L
        var title: String? = null
        var desc: String? = null
        var inText: String? = null
        val builder = StringBuilder()

        var event = parser.eventType
        while (event != XmlPullParser.END_DOCUMENT) {
            when (event) {
                XmlPullParser.START_TAG -> when (parser.name.lowercase()) {
                    "programme" -> {
                        channelId = parser.getAttributeValue(null, "channel")
                        start = parseTime(parser.getAttributeValue(null, "start"))
                        stop = parseTime(parser.getAttributeValue(null, "stop"))
                        title = null
                        desc = null
                    }
                    "title", "desc", "sub-title" -> {
                        inText = parser.name.lowercase()
                        builder.setLength(0)
                    }
                }
                XmlPullParser.TEXT -> if (inText != null) builder.append(parser.text ?: "")
                XmlPullParser.END_TAG -> when (parser.name.lowercase()) {
                    "title" -> if (inText == "title") {
                        title = builder.toString().trim().ifBlank { null }
                        inText = null
                    }
                    "sub-title" -> if (inText == "sub-title" && title.isNullOrBlank()) {
                        title = builder.toString().trim().ifBlank { null }
                        inText = null
                    }
                    "desc" -> if (inText == "desc") {
                        desc = builder.toString().trim().ifBlank { null }
                        inText = null
                    }
                    "programme" -> {
                        val id = channelId
                        val name = title
                        if (id != null && name != null && stop > keepFrom) {
                            if (wanted.isEmpty() || wanted.contains(id)) {
                                out.getOrPut(id) { ArrayList() }.add(
                                    Programme(
                                        start = if (start > 0) start else stop - 1_800_000L,
                                        stop = if (stop > start) stop else start + 1_800_000L,
                                        title = name,
                                        desc = desc,
                                    )
                                )
                            }
                        }
                        channelId = null
                        title = null
                        desc = null
                    }
                }
            }
            event = parser.next()
        }

        out.values.forEach { list -> list.sortBy { it.start } }
        return out
    }

    /** XMLTV times look like "20260108123000 +0000" (offset optional). */
    fun parseTime(value: String?): Long {
        if (value.isNullOrBlank()) return 0L
        val text = value.trim()
        val digits = text.take(14).filter { it.isDigit() }
        if (digits.length < 8) return 0L
        val year = digits.substring(0, 4).toIntOrNull() ?: return 0L
        val month = digits.substring(4, 6).toIntOrNull() ?: return 0L
        val day = digits.substring(6, 8).toIntOrNull() ?: return 0L
        val hour = if (digits.length >= 10) digits.substring(8, 10).toIntOrNull() ?: 0 else 0
        val minute = if (digits.length >= 12) digits.substring(10, 12).toIntOrNull() ?: 0 else 0
        val second = if (digits.length >= 14) digits.substring(12, 14).toIntOrNull() ?: 0 else 0

        val calendar = Calendar.getInstance(TimeZone.getTimeZone("UTC"))
        calendar.clear()
        calendar.set(year, month - 1, day, hour, minute, second)
        var ms = calendar.timeInMillis

        val offset = Regex("([+-])(\\d{2}):?(\\d{2})").find(text.substring(14))
        if (offset != null) {
            val sign = if (offset.groupValues[1] == "-") -1 else 1
            val hours = offset.groupValues[2].toIntOrNull() ?: 0
            val minutes = offset.groupValues[3].toIntOrNull() ?: 0
            ms -= sign * ((hours * 60 + minutes) * 60_000L)
        }
        return ms
    }

    fun clock(ms: Long): String {
        val calendar = Calendar.getInstance()
        calendar.timeInMillis = ms
        val hh = calendar.get(Calendar.HOUR_OF_DAY).toString().padStart(2, '0')
        val mm = calendar.get(Calendar.MINUTE).toString().padStart(2, '0')
        return "$hh:$mm"
    }
}
