package app.tvhome.launcher

import android.app.Application

/**
 * Turns the helpers back on if they were switched off and starts the background checks (ARC, boot-to-TV flag) whenever this app's process starts: at boot for the
 * accessibility helper or boot receiver, or for the home screen, whichever comes first.
 */
class TvHomeApp : Application() {
    override fun onCreate() {
        super.onCreate()
        SelfRepair.run(this)
        TvSystem.startArcKeeper(this)
        MusicWatcher.start(this)
        TailscaleKeeper.start(this)
        WifiKeeper.start(this)
    }
}
