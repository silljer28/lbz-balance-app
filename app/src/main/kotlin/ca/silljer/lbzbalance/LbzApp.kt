package ca.silljer.lbzbalance

import android.app.Application

/** Lives as long as the app's process, so what it holds outlasts any one screen. */
class LbzApp : Application() {
    lateinit var recorder: Recorder
        private set

    override fun onCreate() {
        super.onCreate()
        recorder = Recorder(this)
    }
}
