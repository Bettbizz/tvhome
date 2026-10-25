package app.tvhome.launcher

import android.app.Application

/**
 * Starts the background checks (ARC, boot-to-TV flag) whenever this app's process starts: at boot for the
 * accessibility helper or boot receiver, or for the home screen, whichever comes first.
 */
class TvHomeApp : Application() {
    override fun onCreate() {
        super.onCreate()
        TvSystem.startArcKeeper(this)
        MusicWatcher.start(this)
    }
}
