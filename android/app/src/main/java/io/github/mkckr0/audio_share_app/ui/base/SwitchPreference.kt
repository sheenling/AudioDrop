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

package io.github.mkckr0.audio_share_app.ui.base

import androidx.compose.foundation.layout.Column
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.datastore.preferences.core.booleanPreferencesKey
import androidx.datastore.preferences.core.edit
import io.github.mkckr0.audio_share_app.model.appSettingsDataStore
import io.github.mkckr0.audio_share_app.ui.screen.SettingSwitch
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.launch

/**
 * DataStore-backed switch row, laid out like every other page (a row inside a white card).
 *
 * `onChange` must fire AFTER the write: the Audio page's callback re-reads DataStore to refresh the
 * DSP singletons, and calling it first would feed them stale values.
 */
@Composable
private fun BaseSwitchPreference(
    icon: ImageVector?,
    key: String,
    title: String,
    defaultValue: Boolean,
    summaryOn: String,
    summaryOff: String,
    onChange: ((checked: Boolean) -> Unit)?,
) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    val prefKey = remember { booleanPreferencesKey(key) }

    val checked = remember {
        context.appSettingsDataStore.data.map {
            it[prefKey] ?: defaultValue
        }
    }.collectAsState(null).value  // null states loading

    val toggle = { next: Boolean ->
        if (checked != null) {
            scope.launch {
                context.appSettingsDataStore.edit {
                    it[prefKey] = next
                }
                onChange?.invoke(next)
            }
        }
    }

    if (checked != null) {
        // When the state-specific summary is blank, fall back to the other one rather than showing
        // no summary at all. The Audio page's eight switches only set summaryOff ("what this does"):
        // turning one on used to make the summary vanish — the card shrank to title+switch, looking
        // broken. Conversely the Settings page's three switches only set summaryOn.
        val summary = if (checked) {
            summaryOn.ifBlank { summaryOff }
        } else {
            summaryOff.ifBlank { summaryOn }
        }
        SettingSwitch(
            title = title,
            checked = checked,
            onCheckedChange = toggle,
            summary = summary.ifEmpty { null },
            icon = icon,
        )
    } else {
        // Placeholder while the value loads from disk, so the page height does not jump.
        Column(modifier = Modifier) {
            Text(text = title, style = MaterialTheme.typography.bodyMedium)
        }
    }
}

@Composable
fun SwitchPreference(
    icon: ImageVector? = null,
    key: String,
    title: String,
    defaultValue: Boolean = false,
    summaryOn: String = "",
    summaryOff: String = "",
    onChange: ((checked: Boolean) -> Unit)? = null,
) {
    BaseSwitchPreference(icon, key, title, defaultValue, summaryOn, summaryOff, onChange)
}
