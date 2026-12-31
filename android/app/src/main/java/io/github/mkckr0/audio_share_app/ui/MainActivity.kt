/*
 *    Copyright 2022-2024 mkckr0 <https://github.com/mkckr0>
 *
 *    Licensed under the Apache License, Version 2.0 (the "License");
 *    you may not use this file except in compliance with the License.
 *    You may obtain a copy of the License at
 *
 *        http://www.apache.org/licenses/LICENSE-2.0
 *
 *    Unless required by applicable law or agreed to in writing, software
 *    distributed under the License is distributed on an "AS IS" BASIS,
 *    WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
 *    See the License for the specific language governing permissions and
 *    limitations under the License.
 */

package io.github.mkckr0.audio_share_app.ui

import android.Manifest
import android.content.ComponentName
import android.os.Build
import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.activity.SystemBarStyle
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.core.os.bundleOf
import androidx.media3.session.MediaController
import androidx.media3.session.SessionToken
import com.google.common.util.concurrent.ListenableFuture
import io.github.mkckr0.audio_share_app.audio.PlaybackCapture
import io.github.mkckr0.audio_share_app.inject.InjectText
import io.github.mkckr0.audio_share_app.service.FloatingService
import io.github.mkckr0.audio_share_app.service.PlaybackService
import io.github.mkckr0.audio_share_app.ui.screen.MainScreen
import io.github.mkckr0.audio_share_app.ui.theme.AppTheme
import kotlinx.coroutines.guava.await

class MainActivity : ComponentActivity() {

    private lateinit var _mediaControllerFuture: ListenableFuture<MediaController>

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)

        // Static strings for the inject subsystem live outside the UI (instrumentation/writer threads).
        InjectText.init(this)

        // If the previous process was killed while 本机外放 had muted STREAM_MUSIC, put the saved
        // volume back before the UI (or the user) has to notice a silent phone.
        PlaybackCapture.SpeakerMute.recover(this)

        // The app palette is always light (AudioDropColors + Theme.Material.Light) on every Android
        // version. enableEdgeToEdge()'s default SystemBarStyle.auto follows the *system* dark mode
        // to choose the status/navigation bar icon colour, so on a phone in dark mode the icons
        // turned white on our light canvas — invisible. On Android 15 (targetSdk 35 enforces
        // edge-to-edge) that is unavoidable without forcing the light style. Keep the stock light
        // scrims but always request dark icons ("light" system bars).
        enableEdgeToEdge(
            statusBarStyle = SystemBarStyle.auto(
                android.graphics.Color.TRANSPARENT,
                android.graphics.Color.TRANSPARENT,
            ) { false },
            navigationBarStyle = SystemBarStyle.auto(0xE6FFFFFF.toInt(), 0x801B1B1B.toInt()) { false },
        )
        setContent {
            AppTheme {
                MainScreen()
            }
        }

        // request permissions
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            requestPermissions(arrayOf(Manifest.permission.POST_NOTIFICATIONS), 0)
        }

        // Floating ball: the service does not survive a force-stop, so put it back when the app opens and
        // the user had left it on. `canShow` is the same check the Settings row uses.
        if (FloatingService.canShow(this)) {
            FloatingService.show(this)
        }

        // create MediaController
        val sessionToken =
            SessionToken(this, ComponentName(this, PlaybackService::class.java))
        _mediaControllerFuture = MediaController.Builder(this, sessionToken)
            .setConnectionHints(bundleOf("src" to "MainActivity"))
            .buildAsync()
    }

    override fun onDestroy() {
        MediaController.releaseFuture(_mediaControllerFuture)

        super.onDestroy()
    }

    suspend fun awaitMediaController(): MediaController {
        return _mediaControllerFuture.await()
    }
}
