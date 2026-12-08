/*
 * This Source Code Form is subject to the terms of the Mozilla Public
 * License, v. 2.0. If a copy of the MPL was not distributed with this
 * file, You can obtain one at https://mozilla.org/MPL/2.0/.
 */

package dev.tricked.solidverdant.ui.nextstep

import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import dagger.hilt.android.lifecycle.HiltViewModel
import dev.tricked.solidverdant.BuildConfig
import dev.tricked.solidverdant.data.local.SettingsDataStore
import dev.tricked.solidverdant.nextstep.NextStepChoice
import dev.tricked.solidverdant.nextstep.NextStepFailure
import dev.tricked.solidverdant.nextstep.NextStepPrompt
import dev.tricked.solidverdant.nextstep.NextStepPrompter
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.launch
import javax.inject.Inject

private const val STOP_TIMEOUT_MS = 5_000L

@HiltViewModel
class NextStepViewModel @Inject constructor(private val prompter: NextStepPrompter, private val settings: SettingsDataStore) :
    ViewModel() {

    /** The oldest unanswered question; the next one shows once it is answered or set aside. */
    val prompt: StateFlow<NextStepPrompt?> = prompter.prompts
        .map { it.firstOrNull() }
        .stateIn(viewModelScope, SharingStarted.Eagerly, prompter.prompts.value.firstOrNull())

    /** The oldest refused answer not yet acknowledged in the app. */
    val failure: StateFlow<NextStepFailure?> = prompter.failures
        .map { it.firstOrNull() }
        .stateIn(viewModelScope, SharingStarted.Eagerly, prompter.failures.value.firstOrNull())

    fun dismissFailure(failure: NextStepFailure) = prompter.dismissFailure(failure)

    val enabled: StateFlow<Boolean> = settings.nextStepEnabled
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(STOP_TIMEOUT_MS), false)

    val calendarUrl: StateFlow<String> = settings.shopCalendarUrl
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(STOP_TIMEOUT_MS), BuildConfig.DEFAULT_SHOP_CALENDAR_URL)

    fun setUiVisible(visible: Boolean) = prompter.setUiVisible(visible)

    fun choose(prompt: NextStepPrompt, choice: NextStepChoice) = prompter.choose(prompt, choice)

    fun dismiss(prompt: NextStepPrompt) = prompter.dismiss(prompt)

    fun setEnabled(enabled: Boolean) {
        viewModelScope.launch { settings.setNextStepEnabled(enabled) }
    }

    fun setCalendarUrl(url: String) {
        viewModelScope.launch { settings.setShopCalendarUrl(url) }
    }
}
