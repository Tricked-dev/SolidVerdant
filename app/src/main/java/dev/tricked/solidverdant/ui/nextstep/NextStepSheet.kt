/*
 * This Source Code Form is subject to the terms of the Mozilla Public
 * License, v. 2.0. If a copy of the MPL was not distributed with this
 * file, You can obtain one at https://mozilla.org/MPL/2.0/.
 */

package dev.tricked.solidverdant.ui.nextstep

import android.content.Intent
import android.widget.Toast
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.selection.selectable
import androidx.compose.foundation.selection.selectableGroup
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.ModalBottomSheet
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.rememberModalBottomSheetState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.drawBehind
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalResources
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.core.net.toUri
import androidx.hilt.lifecycle.viewmodel.compose.hiltViewModel
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import dev.tricked.solidverdant.R
import dev.tricked.solidverdant.nextstep.NextStepChoice
import dev.tricked.solidverdant.nextstep.NextStepFailure
import dev.tricked.solidverdant.nextstep.NextStepPrompt
import dev.tricked.solidverdant.nextstep.NextStepRoute
import dev.tricked.solidverdant.nextstep.NextStepText
import dev.tricked.solidverdant.nextstep.RouteStop
import dev.tricked.solidverdant.nextstep.RouteStopState
import dev.tricked.solidverdant.nextstep.ShopCalendarClient
import dev.tricked.solidverdant.ui.theme.Dimens

object NextStepTestTags {
    const val SHEET = "next_step_sheet"
    const val NOT_YET = "next_step_not_yet"
    const val SEND = "next_step_send"
    const val FAILURE = "next_step_failure"
    const val SWITCH = "next_step_switch"
    const val URL_FIELD = "next_step_url"

    /** The route stop for `prompt.choices[index]`. */
    fun choice(index: Int) = "next_step_choice_$index"
}

/**
 * Hosts the "what's next" sheet for the whole app, and tells the prompter whether the app is on
 * screen, so a stop made while it is away asks by notification instead.
 */
@Composable
fun NextStepHost(viewModel: NextStepViewModel = hiltViewModel()) {
    val lifecycleOwner = LocalLifecycleOwner.current
    DisposableEffect(lifecycleOwner) {
        val observer = LifecycleEventObserver { _, event ->
            when (event) {
                Lifecycle.Event.ON_START -> viewModel.setUiVisible(true)
                Lifecycle.Event.ON_STOP -> viewModel.setUiVisible(false)
                else -> Unit
            }
        }
        lifecycleOwner.lifecycle.addObserver(observer)
        onDispose {
            lifecycleOwner.lifecycle.removeObserver(observer)
            viewModel.setUiVisible(false)
        }
    }

    val failure by viewModel.failure.collectAsStateWithLifecycle()
    failure?.let { refused -> NextStepFailureDialog(refused, onDismiss = { viewModel.dismissFailure(refused) }) }

    val prompt by viewModel.prompt.collectAsStateWithLifecycle()
    val current = prompt ?: return
    val context = LocalContext.current
    val resources = LocalResources.current
    NextStepSheet(
        prompt = current,
        onChoose = { choice ->
            viewModel.choose(current, choice)
            val message = resources.getString(R.string.next_step_sending, current.part.partNumber.ifBlank { "…" })
            Toast.makeText(context, message, Toast.LENGTH_SHORT).show()
        },
        onDismiss = { viewModel.dismiss(current) },
    )
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun NextStepSheet(prompt: NextStepPrompt, onChoose: (NextStepChoice) -> Unit, onDismiss: () -> Unit) {
    val sheetState = rememberModalBottomSheetState(skipPartiallyExpanded = true)
    ModalBottomSheet(
        onDismissRequest = onDismiss,
        sheetState = sheetState,
        modifier = Modifier.testTag(NextStepTestTags.SHEET),
    ) {
        // Keyed by the stop, so saved state never carries over from one question to the next.
        key(prompt.entryId) {
            NextStepSheetContent(prompt = prompt, onChoose = onChoose, onDismiss = onDismiss)
        }
    }
}

/** At most this many stops fit across a phone; later stops past it are left off the map. */
private const val MAX_ROUTE_STOPS = 5

/**
 * The sheet's body: the part's route with where it is now and where it can go, the likeliest stop
 * already picked, one button that says what will happen, and "Not yet".
 */
@Composable
fun NextStepSheetContent(prompt: NextStepPrompt, onChoose: (NextStepChoice) -> Unit, onDismiss: () -> Unit) {
    val resources = LocalResources.current
    val title = remember(prompt) { NextStepText.title(resources, prompt.part) }
    val jobLine = remember(prompt) { NextStepText.jobLine(resources, prompt.part) }
    val stops = remember(prompt) { NextStepRoute.stops(prompt).take(MAX_ROUTE_STOPS) }
    // Saved by index so the picked stop survives rotation; keyed by the stop it belongs to.
    var selectedIndex by rememberSaveable(prompt.entryId) { mutableIntStateOf(0) }
    val selected = prompt.choices.getOrElse(selectedIndex) { prompt.choices.first() }
    val sendLabel = remember(prompt, selected) { NextStepText.send(resources, prompt.part, selected) }

    Column(
        modifier = Modifier
            .fillMaxWidth()
            .verticalScroll(rememberScrollState())
            .navigationBarsPadding()
            .padding(horizontal = Dimens.Space24)
            .padding(bottom = Dimens.Space24),
        verticalArrangement = Arrangement.spacedBy(Dimens.Space12),
    ) {
        Column(verticalArrangement = Arrangement.spacedBy(Dimens.Space4)) {
            Text(
                text = title,
                style = MaterialTheme.typography.titleLarge,
                modifier = Modifier.semantics { heading() },
            )
            jobLine?.let {
                Text(
                    text = it,
                    style = MaterialTheme.typography.bodyMedium,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
        }
        RouteMap(
            stops = stops,
            choices = prompt.choices,
            selected = selected,
            onSelect = { choice -> selectedIndex = prompt.choices.indexOf(choice).coerceAtLeast(0) },
        )
        Button(
            onClick = { onChoose(selected) },
            modifier = Modifier
                .fillMaxWidth()
                .heightIn(min = Dimens.MinTouchTarget)
                .testTag(NextStepTestTags.SEND),
        ) {
            Text(sendLabel)
        }
        TextButton(
            onClick = onDismiss,
            modifier = Modifier
                .fillMaxWidth()
                .heightIn(min = Dimens.MinTouchTarget)
                .testTag(NextStepTestTags.NOT_YET),
        ) {
            Text(stringResource(R.string.next_step_not_yet))
        }
    }
}

@Composable
private fun RouteMap(stops: List<RouteStop>, choices: List<NextStepChoice>, selected: NextStepChoice, onSelect: (NextStepChoice) -> Unit) {
    val lineColor = MaterialTheme.colorScheme.outlineVariant
    Row(modifier = Modifier.fillMaxWidth().selectableGroup()) {
        stops.forEachIndexed { index, stop ->
            val name = NextStepText.stop(LocalResources.current, stop.label)
            val choice = stop.choice
            val isSelected = choice != null && choice == selected
            val stopModifier = if (choice != null) {
                Modifier
                    .selectable(selected = isSelected, role = Role.RadioButton, onClick = { onSelect(choice) })
                    .testTag(NextStepTestTags.choice(choices.indexOf(choice)))
            } else {
                val description = stringResource(
                    if (stop.state ==
                        RouteStopState.CURRENT
                    ) {
                        R.string.next_step_stop_state_current
                    } else {
                        R.string.next_step_stop_state_later
                    },
                    name,
                )
                Modifier.clearAndSetSemantics { contentDescription = description }
            }
            Column(
                horizontalAlignment = Alignment.CenterHorizontally,
                verticalArrangement = Arrangement.spacedBy(Dimens.Space4),
                modifier = Modifier
                    .weight(1f)
                    .heightIn(min = Dimens.MinTouchTarget)
                    .then(stopModifier)
                    .padding(vertical = Dimens.Space4),
            ) {
                Box(
                    contentAlignment = Alignment.Center,
                    modifier = Modifier
                        .fillMaxWidth()
                        .height(Dimens.IconMedium)
                        // The rail joining this stop to its neighbours, behind the dot.
                        .drawBehind {
                            val y = size.height / 2
                            val stroke = Dimens.Space2.toPx()
                            if (index > 0) drawLine(lineColor, Offset(0f, y), Offset(size.width / 2, y), stroke)
                            if (index < stops.lastIndex) drawLine(lineColor, Offset(size.width / 2, y), Offset(size.width, y), stroke)
                        },
                ) {
                    RouteDot(state = stop.state, selected = isSelected)
                }
                Text(
                    text = name,
                    style = MaterialTheme.typography.labelMedium,
                    color = if (stop.state == RouteStopState.LATER) {
                        MaterialTheme.colorScheme.onSurfaceVariant
                    } else {
                        MaterialTheme.colorScheme.onSurface
                    },
                    fontWeight = if (isSelected || stop.state == RouteStopState.CURRENT) FontWeight.SemiBold else null,
                    textAlign = TextAlign.Center,
                    maxLines = 2,
                    overflow = TextOverflow.Ellipsis,
                )
                if (stop.state == RouteStopState.CURRENT) {
                    Text(
                        text = stringResource(R.string.next_step_now),
                        style = MaterialTheme.typography.labelSmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
            }
        }
    }
}

/** Ringed for where the part is, filled for the picked stop, outlined for the rest. */
@Composable
private fun RouteDot(state: RouteStopState, selected: Boolean) {
    val colors = MaterialTheme.colorScheme
    val (fill, ring) = when {
        selected -> colors.primary to colors.primary
        state == RouteStopState.CURRENT -> colors.surface to colors.primary
        state == RouteStopState.CHOICE -> colors.surface to colors.primary
        else -> colors.surface to colors.outlineVariant
    }
    Box(
        modifier = Modifier
            .size(Dimens.IconMedium)
            .then(
                if (state == RouteStopState.CURRENT) {
                    Modifier.border(Dimens.Space4, colors.primary.copy(alpha = CURRENT_HALO_ALPHA), CircleShape)
                } else {
                    Modifier
                },
            )
            .padding(if (state == RouteStopState.CURRENT) Dimens.Space4 else Dimens.Space1)
            .clip(CircleShape)
            .background(fill)
            .border(Dimens.Space2, ring, CircleShape),
    )
}

/** How strongly the halo marks the current stop: visible, but quieter than the picked stop. */
private const val CURRENT_HALO_ALPHA = 0.2f

/** A refused answer, said in the app as well as in the notification. */
@Composable
private fun NextStepFailureDialog(failure: NextStepFailure, onDismiss: () -> Unit) {
    val context = LocalContext.current
    val calendar = remember(failure.baseUrl) {
        ShopCalendarClient.parseBaseUrl(failure.baseUrl)?.newBuilder()?.addPathSegment("calendar")?.build()?.toString()
    }
    AlertDialog(
        onDismissRequest = onDismiss,
        title = {
            Text(
                if (failure.partNumber.isBlank()) {
                    stringResource(R.string.next_step_failed_title_unnamed)
                } else {
                    stringResource(R.string.next_step_failed_title, failure.partNumber)
                },
            )
        },
        text = { Text(failure.reason?.takeIf { it.isNotBlank() } ?: stringResource(R.string.next_step_failed_text)) },
        confirmButton = { TextButton(onClick = onDismiss) { Text(stringResource(R.string.next_step_ok)) } },
        dismissButton = calendar?.let { url ->
            {
                TextButton(onClick = {
                    onDismiss()
                    runCatching { context.startActivity(Intent(Intent.ACTION_VIEW, url.toUri())) }
                }) { Text(stringResource(R.string.next_step_open_calendar)) }
            }
        },
        modifier = Modifier.testTag(NextStepTestTags.FAILURE),
    )
}
