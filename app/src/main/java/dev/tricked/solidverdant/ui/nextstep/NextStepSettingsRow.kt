/*
 * This Source Code Form is subject to the terms of the Mozilla Public
 * License, v. 2.0. If a copy of the MPL was not distributed with this
 * file, You can obtain one at https://mozilla.org/MPL/2.0/.
 */

package dev.tricked.solidverdant.ui.nextstep

import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.expandVertically
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.shrinkVertically
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.input.KeyboardType
import androidx.hilt.lifecycle.viewmodel.compose.hiltViewModel
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import dev.tricked.solidverdant.R
import dev.tricked.solidverdant.nextstep.ShopCalendarClient
import dev.tricked.solidverdant.ui.theme.Dimens

/** The settings-drawer switch for the "what's next" prompt, and the calendar it talks to. */
@Composable
fun NextStepSettingsRow(viewModel: NextStepViewModel = hiltViewModel()) {
    val enabled by viewModel.enabled.collectAsStateWithLifecycle()
    val storedUrl by viewModel.calendarUrl.collectAsStateWithLifecycle()
    NextStepSettings(
        enabled = enabled,
        storedUrl = storedUrl,
        onEnabledChange = viewModel::setEnabled,
        onUrlChange = viewModel::setCalendarUrl,
    )
}

@Composable
fun NextStepSettings(enabled: Boolean, storedUrl: String, onEnabledChange: (Boolean) -> Unit, onUrlChange: (String) -> Unit) {
    // Typed text stays local so the stored value catching up never moves the cursor.
    var typedUrl by rememberSaveable { mutableStateOf<String?>(null) }
    val url = typedUrl ?: storedUrl
    val urlInvalid = url.isNotBlank() && ShopCalendarClient.parseBaseUrl(url) == null

    Column(modifier = Modifier.fillMaxWidth()) {
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .padding(horizontal = Dimens.Space16, vertical = Dimens.Space12),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Column(modifier = Modifier.weight(1f)) {
                Text(stringResource(R.string.next_step_setting), style = MaterialTheme.typography.bodyLarge)
                Text(
                    stringResource(R.string.next_step_setting_description),
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
            Switch(
                checked = enabled,
                onCheckedChange = onEnabledChange,
                modifier = Modifier
                    .testTag(NextStepTestTags.SWITCH)
                    .heightIn(min = Dimens.MinTouchTarget),
            )
        }
        AnimatedVisibility(
            visible = enabled,
            enter = fadeIn() + expandVertically(),
            exit = fadeOut() + shrinkVertically(),
        ) {
            OutlinedTextField(
                value = url,
                onValueChange = {
                    typedUrl = it
                    onUrlChange(it)
                },
                label = { Text(stringResource(R.string.next_step_calendar_address)) },
                singleLine = true,
                isError = urlInvalid || url.isBlank(),
                supportingText = when {
                    url.isBlank() -> {
                        { Text(stringResource(R.string.next_step_calendar_address_missing)) }
                    }
                    urlInvalid -> {
                        { Text(stringResource(R.string.next_step_calendar_address_invalid)) }
                    }
                    else -> null
                },
                keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Uri, imeAction = ImeAction.Done),
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(horizontal = Dimens.Space16)
                    .padding(bottom = Dimens.Space12)
                    .testTag(NextStepTestTags.URL_FIELD),
            )
        }
    }
}
