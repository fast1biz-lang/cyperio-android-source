package com.v2ray.ang.handler

import android.app.Activity
import android.content.Context
import java.io.File

/**
 * Cyperio, Google Play build: the app never updates itself - Google Play does that. The panel still sends
 * X-Cyperio-Update with the subscription; it is ignored here, so no "new version" notice, no download and no
 * installer (and no REQUEST_INSTALL_PACKAGES). Same API as the APK build's CyperioUpdate (src/direct).
 */
object CyperioUpdate {
    const val EXTRA_UPDATE = "cyperio_update"

    fun offer(context: Context, offered: String) {}

    suspend fun fetch(context: Context, subUrl: String, progress: (Int) -> Unit): File? = null

    fun installFile(activity: Activity, file: File) {}

    fun resumePending(activity: Activity) {}
}
