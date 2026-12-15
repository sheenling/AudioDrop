/*
 *    Settings page skeleton: a page = several cards, each card a title + rows. This was originally
 *    audio-share's `PreferenceScreen` / `PreferenceCategory` / `ListItem` Material list layout — a
 *    completely different look from the white-cards-with-dotted-titles used on Home/Inject/Audio.
 *    Only this shell remains for reuse; the visuals come from ui/screen/Common.kt's
 *    CardBox / SettingRow / SettingSwitch, so all four pages look alike.
 */

package io.github.mkckr0.audio_share_app.ui.base

import android.content.Intent
import android.net.Uri
import android.os.Bundle
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.remember
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import io.github.mkckr0.audio_share_app.ui.screen.CardBox
import io.github.mkckr0.audio_share_app.ui.screen.CardTitle
import io.github.mkckr0.audio_share_app.ui.screen.SettingRow

data class PreferenceIntent(
    val action: String,
    val data: String?,
    val extras: Bundle?
)

@Composable
fun rememberIntent(action: String, data: String? = null, extras: Bundle? = null): PreferenceIntent {
    return remember { PreferenceIntent(action, data, extras) }
}

/** Scroll container for the Settings page. The title is a separate parameter, page-level like the other three pages. */
@Composable
fun PreferenceScreen(title: String? = null, content: @Composable () -> Unit) {
    val scrollState = rememberScrollState()
    Column(
        modifier = Modifier
            .verticalScroll(scrollState)
            .padding(horizontal = 16.dp, vertical = 12.dp),
        verticalArrangement = Arrangement.spacedBy(12.dp),
    ) {
        if (title != null) {
            Text(
                text = title,
                style = MaterialTheme.typography.headlineSmall,
                fontWeight = FontWeight.SemiBold,
            )
        }
        content()
    }
}

/** One card: title + content, laid out exactly like the other pages' CardBox. */
@Composable
fun PreferenceCategory(title: String, content: @Composable () -> Unit) {
    CardBox {
        CardTitle(title)
        content()
    }
}

/**
 * A tappable row. `intent` and `onClick` are alternatives: the former launches a system page directly.
 */
@Composable
fun Preference(
    icon: ImageVector? = null,
    title: String,
    summary: String? = null,
    intent: PreferenceIntent? = null,
    onClick: (() -> Unit)? = null,
) {
    val context = LocalContext.current
    SettingRow(
        title = title,
        summary = summary,
        icon = icon,
        onClick = if (onClick == null && intent == null) {
            null
        } else {
            {
                onClick?.invoke()
                intent?.let {
                    runCatching {
                        context.startActivity(Intent(it.action).apply {
                            if (it.data != null) {
                                data = Uri.parse(it.data)
                            }
                            if (it.extras != null) {
                                putExtras(it.extras)
                            }
                        })
                    }
                }
            }
        },
    )
}
