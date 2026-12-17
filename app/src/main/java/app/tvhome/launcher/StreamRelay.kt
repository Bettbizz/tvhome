package app.tvhome.launcher

/**
 * The live stream Bizflix's player hands to the launcher while a video is playing (broadcast
 * "app.bizflix.tv.PLAY_INFO" every second and when paused). Orbit's top-left PiP card plays this same
 * stream itself, because the TV firmware has no Android picture-in-picture support
 * (android.software.picture_in_picture is missing, so enterPictureInPictureMode() returns false).
 */
internal object StreamRelay {
    class Info(
        val url: String,
        val mime: String,
        val ua: String,
        val referer: String,
        val origin: String,
        val cookie: String,
        val title: String,
        val isLive: Boolean,
        val state: String,
        val positionMs: Long,
        val durationMs: Long,
        val at: Long
    ) {
        fun headers(): Map<String, String> {
            val map = HashMap<String, String>()
            map["User-Agent"] = ua.ifEmpty {
                "Mozilla/5.0 (Linux; Android 12; TV) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/120.0 Safari/537.36"
            }
            if (referer.isNotEmpty()) map["Referer"] = referer
            if (origin.isNotEmpty()) map["Origin"] = origin
            if (cookie.isNotEmpty()) map["Cookie"] = cookie
            return map
        }
    }

    @Volatile var latest: Info? = null
    @Volatile var lastPlayingAt: Long = 0L
    /** True after the user came home from a video that was playing; the PiP card shows until dismissed. */
    @Volatile var showOnHome: Boolean = false

    fun onInfo(i: Info) {
        latest = i
        if (i.state == "playing") lastPlayingAt = System.currentTimeMillis()
    }

    /** The current info when a video was playing within the last 6 seconds (survives a short rebuffer). */
    fun playingRecently(): Info? {
        val i = latest ?: return null
        return if (System.currentTimeMillis() - lastPlayingAt <= 6_000L) i else null
    }
}
