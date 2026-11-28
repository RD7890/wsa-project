package com.rohan.wsa

import android.app.Application

class WsaApp : Application() {

    /** Called from the floating window's Start button. Needs an Activity to launch the
     *  media-projection permission dialog, so we store a callback the Activity registers. */
    var startCallback: (() -> Unit)? = null

    fun requestStart() {
        startCallback?.invoke()
    }
}
