package app.tvhome.player

import android.app.ActivityManager
import android.content.Context
import android.media.MediaCodecInfo
import android.media.MediaCodecList
import android.os.Build
import android.util.DisplayMetrics
import android.view.WindowManager
import android.webkit.WebSettings

/**
 * What this TV can actually decode. This is the first thing to look at when a channel
 * plays badly: a stream the box has no hardware decoder for falls back to software and
 * stutters no matter how good the network is.
 */
object DeviceInfo {

    data class Line(val label: String, val value: String, val warn: Boolean = false)

    fun overview(context: Context): List<Line> {
        val lines = ArrayList<Line>()
        lines += Line("Device", "${Build.MANUFACTURER} ${Build.MODEL}")
        lines += Line("Android", "${Build.VERSION.RELEASE} (API ${Build.VERSION.SDK_INT})")
        lines += Line("Chipset", "${Build.HARDWARE} · ${Build.BOARD}")

        val metrics = DisplayMetrics()
        runCatching {
            val wm = context.getSystemService(Context.WINDOW_SERVICE) as WindowManager
            @Suppress("DEPRECATION")
            wm.defaultDisplay.getRealMetrics(metrics)
        }
        lines += Line("Screen", "${metrics.widthPixels} × ${metrics.heightPixels} @ ${metrics.densityDpi} dpi")

        runCatching {
            val wm = context.getSystemService(Context.WINDOW_SERVICE) as WindowManager
            @Suppress("DEPRECATION")
            val refresh = wm.defaultDisplay.refreshRate
            lines += Line("Refresh", "%.2f Hz".format(refresh))
        }

        runCatching {
            val am = context.getSystemService(Context.ACTIVITY_SERVICE) as ActivityManager
            val info = ActivityManager.MemoryInfo()
            am.getMemoryInfo(info)
            val totalMb = info.totalMem / (1024 * 1024)
            val availMb = info.availMem / (1024 * 1024)
            lines += Line(
                "Memory",
                "$availMb MB free of $totalMb MB",
                warn = totalMb in 1..2600
            )
        }

        runCatching {
            val ua = WebSettings.getDefaultUserAgent(context)
            val chrome = Regex("Chrome/([0-9.]+)").find(ua)?.groupValues?.get(1)
            lines += Line("WebView", chrome?.let { "Chromium $it" } ?: ua.take(60))
        }

        return lines
    }

    /** Hardware decoders first, grouped by mime type, so playback support is obvious. */
    fun codecs(): List<Line> {
        val byMime = LinkedHashMap<String, MutableList<String>>()
        runCatching {
            val list = MediaCodecList(MediaCodecList.ALL_CODECS)
            list.codecInfos
                .filter { !it.isEncoder }
                .forEach { codec ->
                    val hardware = if (Build.VERSION.SDK_INT >= 29) codec.isHardwareAccelerated else true
                    val tag = if (hardware) "HW" else "SW"
                    codec.supportedTypes.forEach { mime ->
                        val entry = StringBuilder(tag)
                        runCatching {
                            val caps = codec.getCapabilitiesForType(mime)
                            val video = caps.videoCapabilities
                            if (video != null) {
                                entry.append(" ≤").append(video.supportedWidths.upper)
                                entry.append("x").append(video.supportedHeights.upper)
                                entry.append(" @").append("%.0f".format(video.supportedFrameRates.upper))
                            }
                        }
                        byMime.getOrPut(mime) { ArrayList() }.add(entry.toString())
                    }
                }
        }
        val order = listOf(
            "video/avc", "video/hevc", "video/av01", "video/x-vnd.on2.vp9", "video/vp9",
            "audio/mp4a-latm", "audio/ac3", "audio/eac3", "audio/opus", "audio/flac"
        )
        val keys = byMime.keys.sortedBy { mime ->
            val index = order.indexOf(mime)
            if (index >= 0) index else 100
        }
        return keys.map { mime ->
            val entries = byMime[mime].orEmpty().distinct()
            val hardware = entries.any { it.startsWith("HW") }
            Line(mime, entries.joinToString(", ").ifBlank { "-" }, warn = !hardware)
        }
    }
}
