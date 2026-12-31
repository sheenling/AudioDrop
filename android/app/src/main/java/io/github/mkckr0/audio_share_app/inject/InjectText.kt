/*
 *    Localized text for the injection subsystem.
 *
 *    Those messages are produced on instrumentation, shell and writer threads that have no
 *    Activity at hand, yet every one of them ends up in front of the user (status card, channel
 *    error hint, pairing notification). The context is installed before any of those paths can
 *    run: MainActivity for UI-initiated flows, InjectInstrumentation for the adb route, and
 *    InjectionChannel.start / WirelessAdb for every caller that passes one in.
 */

package io.github.mkckr0.audio_share_app.inject

import android.annotation.SuppressLint
import android.content.Context
import androidx.annotation.StringRes

// The field only ever holds applicationContext: it must outlive any Activity by design.
@SuppressLint("StaticFieldLeak")
object InjectText {

    @SuppressLint("StaticFieldLeak")
    @Volatile
    private var app: Context? = null

    fun init(context: Context) {
        app = context.applicationContext
    }

    fun get(@StringRes id: Int, vararg args: Any): String {
        val context = app ?: return ""
        return context.getString(id, *args)
    }
}
