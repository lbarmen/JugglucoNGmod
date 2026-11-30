@file:OptIn(ExperimentalLayoutApi::class)

package tk.glucodata.mod.pumpbt

import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ColumnScope
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Button
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableLongStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import kotlinx.coroutines.delay
import tk.glucodata.R
import tk.glucodata.ui.components.IconTile
import tk.glucodata.ui.components.SectionLabel
import tk.glucodata.ui.symbols.Symbols

/**
 * JugglucoNGmod, pump over Bluetooth: the pairing wizard at the top of the pump window (plan G2b, point 1; window
 * variant A of 29.11 - one card with "Step N of 4"; steps - [PumpBtWindow.wizardStep], their lines and buttons -
 * [PumpBtWindow.wizardLines], [PumpBtWindow.wizardButtons]). The warnings before the first pairing (series brief,
 * decision 14) as items with a title, the way back folded; the phone; the start (MiniMed Mobile stopped and unpaired
 * on the pump, "Mobile NNNNNN" chosen on the pump, the request confirmed on the phone) as numbered steps with the pump
 * menu path; the key database downloaded by the start (decision 11; Retry, Cancel, Load from file); the pairing with its
 * wait time and the advice after a failed one (decision 12; the other name only then); paired - "Permanent operation"
 * or "Pair again".
 */
@Composable
internal fun WizardSection(
    step: PumpBtWizardStep,
    state: PumpBtUiState,
    source: PumpBtSourceState,
    actions: PumpBtScreenActions,
    onTurnOn: () -> Unit,
) {
    SectionLabel(stringResource(R.string.mod_pumpbt_section_wizard), topPadding = 8.dp)
    WizardCard {
        val n = PumpBtWindow.wizardStepNumber(step)
        Column {
            Text(
                stringResource(R.string.mod_pumpbt_wizard_step, n, PumpBtWindow.WIZARD_STEPS),
                style = MaterialTheme.typography.labelMedium,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
            StepBar(n)
        }
        Text(stepTitle(step), style = MaterialTheme.typography.titleLarge)
        WizardLines(step, state, source)
        Spacer(Modifier.height(2.dp))
        val controls = PumpBtWindow.controls(state, source)
        PumpBtWindow.wizardButtons(step, state, source).forEachIndexed { i, button ->
            val enabled = when (button) {
                PumpBtWizardButton.START -> controls.canPairAgain
                PumpBtWizardButton.RETRY, PumpBtWizardButton.LOAD_FILE -> !state.keyLoading
                PumpBtWizardButton.TURN_ON -> controls.canTurnOn
                PumpBtWizardButton.PAIR_AGAIN -> controls.canPairAgain
                else -> true
            }
            val onClick: () -> Unit = when (button) {
                PumpBtWizardButton.ACCEPT -> actions.onAcceptWarnings
                PumpBtWizardButton.ALLOW -> actions.onAllow
                PumpBtWizardButton.START, PumpBtWizardButton.PAIR_AGAIN -> actions.onStartPairing
                // the start that waited for the key: a pairing, or the diagnostics' "Wait for the pump"
                PumpBtWizardButton.RETRY -> if (state.pendingStart == false) actions.onWaitForPump else actions.onStartPairing
                PumpBtWizardButton.CANCEL -> actions.onCancelKey
                PumpBtWizardButton.LOAD_FILE -> actions.onLoadKeyFile
                PumpBtWizardButton.OTHER_NAME -> actions.onTryOtherName
                PumpBtWizardButton.STOP -> actions.onStop
                PumpBtWizardButton.TURN_ON -> onTurnOn
            }
            // the first button is the step's main one; stopping and cancelling never look like the way forward
            if (i == 0 && button != PumpBtWizardButton.STOP && button != PumpBtWizardButton.CANCEL) {
                Button(onClick = onClick, enabled = enabled, modifier = Modifier.fillMaxWidth()) { Text(buttonText(button)) }
            } else {
                OutlinedButton(onClick = onClick, enabled = enabled, modifier = Modifier.fillMaxWidth()) { Text(buttonText(button)) }
            }
        }
    }
}

@Composable
private fun WizardCard(content: @Composable ColumnScope.() -> Unit) {
    Card(
        Modifier.fillMaxWidth(),
        shape = RoundedCornerShape(20.dp),
        colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surfaceContainerHigh),
    ) {
        Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(10.dp), content = content)
    }
}

/** The thin bar under "Step N of 4". */
@Composable
private fun StepBar(n: Int) {
    Box(
        Modifier.padding(top = 6.dp).fillMaxWidth().height(4.dp).clip(RoundedCornerShape(2.dp))
            .background(MaterialTheme.colorScheme.surfaceContainerHighest),
    ) {
        Box(
            Modifier.fillMaxWidth(n.toFloat() / PumpBtWindow.WIZARD_STEPS).fillMaxHeight().clip(RoundedCornerShape(2.dp))
                .background(MaterialTheme.colorScheme.primary),
        )
    }
}

/**
 * The lines of a wizard step ([PumpBtWindow.wizardLines]): the warnings as items with a title; the steps on the phone
 * and the pump numbered, the pump menu as a path of small plates and the name to pick highlighted.
 */
@Composable
private fun WizardLines(step: PumpBtWizardStep, state: PumpBtUiState, source: PumpBtSourceState) {
    val lines = PumpBtWindow.wizardLines(step, state, source)
    if (step == PumpBtWizardStep.WARNINGS) {
        WarningItems(lines)
        return
    }
    var number = 0
    for (line in lines) {
        when (line) {
            PumpBtWizardLine.PAIR_WAIT -> PairWait(state.pairingStartedAtMs)
            PumpBtWizardLine.PAIRING_FAILED, PumpBtWizardLine.KEY_FAILED, PumpBtWizardLine.FRONT_BLOCKS_PAIRING ->
                BtWarning(lineText(line, state, source))
            PumpBtWizardLine.KEY_NEEDS_INTERNET, PumpBtWizardLine.TURN_ON_HINT, PumpBtWizardLine.OTHER_NAME_HINT ->
                BtHint(lineText(line, state, source))
            PumpBtWizardLine.KEY_LOADING -> Row(verticalAlignment = Alignment.CenterVertically) {
                CircularProgressIndicator(Modifier.size(20.dp), strokeWidth = 2.5.dp)
                Spacer(Modifier.width(12.dp))
                BtBody(lineText(line, state, source))
            }
            PumpBtWizardLine.STOP_MINIMED, PumpBtWizardLine.CONFIRM_ON_PHONE -> {
                number += 1
                NumberedStep(number) { BtBody(lineText(line, state, source)) }
            }
            PumpBtWizardLine.UNPAIR_ON_PUMP -> {
                number += 1
                NumberedStep(number) {
                    BtBody(stringResource(R.string.mod_pumpbt_step_open_on_pump))
                    MenuPath(listOf(R.string.mod_pumpbt_menu_options, R.string.mod_pumpbt_menu_device_options, R.string.mod_pumpbt_menu_managed))
                    BtBody(stringResource(R.string.mod_pumpbt_step_unpair_there))
                }
            }
            PumpBtWizardLine.PAIR_ON_PUMP -> {
                number += 1
                NumberedStep(number) {
                    if (step == PumpBtWizardStep.START) {
                        BtBody(stringResource(R.string.mod_pumpbt_step_press_start))
                        MenuPath(listOf(R.string.mod_pumpbt_menu_pair))
                    } else {
                        BtBody(stringResource(R.string.mod_pumpbt_step_open_on_pump))
                        MenuPath(
                            listOf(
                                R.string.mod_pumpbt_menu_options, R.string.mod_pumpbt_menu_device_options,
                                R.string.mod_pumpbt_menu_managed, R.string.mod_pumpbt_menu_pair,
                            ),
                        )
                    }
                    if (state.advertisedName.isNotEmpty()) {
                        BtBody(stringResource(R.string.mod_pumpbt_step_pick))
                        NameChip(state.advertisedName)
                    }
                }
            }
            else -> BtBody(lineText(line, state, source))
        }
    }
}

/** A numbered step: the number in a small circle, the step beside it. */
@Composable
private fun NumberedStep(n: Int, content: @Composable ColumnScope.() -> Unit) {
    Row {
        Box(
            Modifier.size(24.dp).background(MaterialTheme.colorScheme.primaryContainer, CircleShape),
            contentAlignment = Alignment.Center,
        ) {
            Text("$n", style = MaterialTheme.typography.labelLarge, color = MaterialTheme.colorScheme.onPrimaryContainer)
        }
        Spacer(Modifier.width(12.dp))
        Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(4.dp), content = content)
    }
}

/** The pump menu path as small plates with arrows between them ("Options > Device Options > ..."). */
@Composable
private fun MenuPath(items: List<Int>) {
    FlowRow(
        horizontalArrangement = Arrangement.spacedBy(3.dp),
        verticalArrangement = Arrangement.spacedBy(4.dp),
    ) {
        items.forEachIndexed { i, id ->
            if (i > 0) {
                Icon(
                    Symbols.ChevronRightFilled,
                    contentDescription = null,
                    Modifier.size(16.dp).align(Alignment.CenterVertically),
                    tint = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
            Surface(shape = RoundedCornerShape(8.dp), color = MaterialTheme.colorScheme.surfaceContainerLow) {
                Text(
                    stringResource(id),
                    Modifier.padding(horizontal = 8.dp, vertical = 3.dp),
                    style = MaterialTheme.typography.bodySmall,
                )
            }
        }
    }
}

/** The name the person picks on the pump ("Mobile NNNNNN"), highlighted. */
@Composable
private fun NameChip(name: String) {
    Surface(
        shape = RoundedCornerShape(10.dp),
        color = MaterialTheme.colorScheme.primaryContainer,
        contentColor = MaterialTheme.colorScheme.onPrimaryContainer,
    ) {
        Text(name, Modifier.padding(horizontal = 12.dp, vertical = 6.dp), style = MaterialTheme.typography.titleMedium)
    }
}

/**
 * The warnings before the first pairing (decision 14): each with a mark and a short title above the text; the way back
 * to MiniMed Mobile folded under its title.
 */
@Composable
private fun WarningItems(lines: List<PumpBtWizardLine>) {
    for (line in lines) {
        val item = warningItem(line) ?: continue
        Row {
            IconTile(icon = item.icon, tint = MaterialTheme.colorScheme.primary)
            Spacer(Modifier.width(12.dp))
            Column(Modifier.weight(1f)) {
                Text(stringResource(item.title), style = MaterialTheme.typography.titleSmall)
                Text(
                    stringResource(item.text),
                    style = MaterialTheme.typography.bodyMedium,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
        }
    }
    if (PumpBtWizardLine.GO_BACK in lines) {
        var open by rememberSaveable { mutableStateOf(false) }
        Row(
            Modifier.fillMaxWidth().clip(RoundedCornerShape(8.dp)).clickable { open = !open }.padding(vertical = 6.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Icon(
                if (open) Symbols.ExpandLessFilled else Symbols.ExpandMoreFilled,
                contentDescription = null,
                Modifier.size(22.dp),
                tint = MaterialTheme.colorScheme.primary,
            )
            Spacer(Modifier.width(6.dp))
            Text(
                stringResource(R.string.mod_pumpbt_warn_go_back_title),
                style = MaterialTheme.typography.labelLarge,
                color = MaterialTheme.colorScheme.primary,
            )
        }
        if (open) {
            Text(
                stringResource(R.string.mod_pumpbt_warn_go_back),
                style = MaterialTheme.typography.bodyMedium,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
        }
    }
}

private class WarningItem(val icon: ImageVector, val title: Int, val text: Int)

private fun warningItem(line: PumpBtWizardLine): WarningItem? = when (line) {
    PumpBtWizardLine.FAMILY -> WarningItem(Symbols.DevicesFilled, R.string.mod_pumpbt_warn_family_title, R.string.mod_pumpbt_warn_family)
    PumpBtWizardLine.NOT_MEDICAL -> WarningItem(Symbols.VisibilityFilled, R.string.mod_pumpbt_warn_not_medical_title, R.string.mod_pumpbt_warn_not_medical)
    PumpBtWizardLine.UNPAIR_MINIMED_LOSES ->
        WarningItem(Symbols.LinkOffFilled, R.string.mod_pumpbt_warn_unpair_minimed_title, R.string.mod_pumpbt_warn_unpair_minimed)
    PumpBtWizardLine.NOT_CHECKED -> WarningItem(Symbols.InfoFilled, R.string.mod_pumpbt_warn_not_checked_title, R.string.mod_pumpbt_warn_not_checked)
    else -> null
}

/**
 * "Pair again" with the source on ([PumpBtWindow.pairAgainShown]: the lost-bond card, the diagnostics): the wizard's
 * PAIRING lines - the wait, the pump steps, the advice after a failed one - and "Cancel pairing" in sight (critic G2, C-4).
 * The other name is not offered here: with the source on a pairing is always variant A (finding 11).
 */
@Composable
internal fun PairingAgainCard(state: PumpBtUiState, source: PumpBtSourceState, actions: PumpBtScreenActions) {
    Spacer(Modifier.height(12.dp))
    WizardCard {
        Text(stringResource(R.string.mod_pumpbt_wizard_pairing_title), style = MaterialTheme.typography.titleLarge)
        WizardLines(PumpBtWizardStep.PAIRING, state, source)
        Spacer(Modifier.height(2.dp))
        OutlinedButton(onClick = actions.onCancelPairing, modifier = Modifier.fillMaxWidth()) {
            Text(stringResource(R.string.mod_pumpbt_cancel_pairing))
        }
        BtHint(stringResource(R.string.mod_pumpbt_cancel_pairing_hint))
    }
}

@Composable
private fun stepTitle(step: PumpBtWizardStep): String = stringResource(
    when (step) {
        PumpBtWizardStep.WARNINGS -> R.string.mod_pumpbt_wizard_warnings_title
        PumpBtWizardStep.PHONE -> R.string.mod_pumpbt_wizard_phone_title
        PumpBtWizardStep.START -> R.string.mod_pumpbt_wizard_start_title
        PumpBtWizardStep.KEY -> R.string.mod_pumpbt_wizard_key_title
        PumpBtWizardStep.PAIRING -> R.string.mod_pumpbt_wizard_pairing_title
        PumpBtWizardStep.PAIRED, PumpBtWizardStep.NONE -> R.string.mod_pumpbt_wizard_paired_title
    },
)

/** The text of a plain line; the warnings, the pump menu steps and the wait are drawn by themselves. */
@Composable
private fun lineText(line: PumpBtWizardLine, state: PumpBtUiState, source: PumpBtSourceState): String =
    when (line) {
        PumpBtWizardLine.NO_BLUETOOTH -> stringResource(R.string.mod_pumpbt_no_bluetooth)
        PumpBtWizardLine.BLUETOOTH_OFF -> stringResource(R.string.mod_pumpbt_bluetooth_off)
        PumpBtWizardLine.NO_PERMISSION -> stringResource(R.string.mod_pumpbt_no_permissions)
        PumpBtWizardLine.NO_ADVERTISING -> stringResource(R.string.mod_pumpbt_no_advertising)
        PumpBtWizardLine.STOP_MINIMED -> stringResource(R.string.mod_pumpbt_stop_minimed_hint)
        PumpBtWizardLine.CONFIRM_ON_PHONE -> stringResource(R.string.mod_pumpbt_step_confirm)
        PumpBtWizardLine.KEY_NEEDS_INTERNET -> stringResource(R.string.mod_pumpbt_key_needs_internet)
        PumpBtWizardLine.KEY_LOADING -> stringResource(R.string.mod_pumpbt_key_loading)
        PumpBtWizardLine.KEY_FAILED -> stringResource(R.string.mod_pumpbt_key_failed, keyFailureText(state) ?: "—")
        PumpBtWizardLine.FRONT_BLOCKS_PAIRING -> stringResource(R.string.mod_pumpbt_front_pairing)
        PumpBtWizardLine.PAIRING_FAILED -> stringResource(R.string.mod_pumpbt_pairing_failed, state.advertisedName)
        PumpBtWizardLine.OTHER_NAME_HINT -> stringResource(R.string.mod_pumpbt_variant_hint)
        PumpBtWizardLine.OTHER_NAME_ON -> stringResource(R.string.mod_pumpbt_variant_b)
        PumpBtWizardLine.PAIRED -> stringResource(R.string.mod_pumpbt_paired_text)
        PumpBtWizardLine.TURN_ON_HINT -> PumpBtWindow.turnOnHint(state, source)?.let { turnOnHintText(it) } ?: ""
        PumpBtWizardLine.FAMILY, PumpBtWizardLine.NOT_MEDICAL, PumpBtWizardLine.UNPAIR_MINIMED_LOSES,
        PumpBtWizardLine.NOT_CHECKED, PumpBtWizardLine.GO_BACK, PumpBtWizardLine.UNPAIR_ON_PUMP,
        PumpBtWizardLine.PAIR_ON_PUMP, PumpBtWizardLine.PAIR_WAIT -> ""
    }

@Composable
private fun buttonText(button: PumpBtWizardButton): String = stringResource(
    when (button) {
        PumpBtWizardButton.ACCEPT -> R.string.mod_pumpbt_accept
        PumpBtWizardButton.ALLOW -> R.string.mod_pumpbt_allow
        PumpBtWizardButton.START -> R.string.mod_pumpbt_start_pairing
        PumpBtWizardButton.RETRY -> R.string.mod_pumpbt_retry
        PumpBtWizardButton.CANCEL -> R.string.mod_pumpbt_cancel
        PumpBtWizardButton.LOAD_FILE -> R.string.mod_pumpbt_load_key_file
        PumpBtWizardButton.OTHER_NAME -> R.string.mod_pumpbt_other_name
        PumpBtWizardButton.STOP -> R.string.mod_pumpbt_stop
        PumpBtWizardButton.TURN_ON -> R.string.mod_pumpbt_turn_on
        PumpBtWizardButton.PAIR_AGAIN -> R.string.mod_pumpbt_pair_again
    },
)

/**
 * Decision 12: how long the phone has waited for the pump to pair ("usually up to a minute"); it does not stop by
 * itself. Counted from [startedAtMs] (when the window started the pairing), else from when this window first showed
 * the wait - kept over a turned screen (critic B2b, N4).
 */
@Composable
private fun PairWait(startedAtMs: Long?) {
    val firstShown = rememberSaveable { System.currentTimeMillis() }
    val since = startedAtMs ?: firstShown
    var now by remember { mutableLongStateOf(System.currentTimeMillis()) }
    LaunchedEffect(Unit) {
        while (true) {
            delay(1000)
            now = System.currentTimeMillis()
        }
    }
    val sec = ((now - since) / 1000).coerceAtLeast(0)
    Surface(Modifier.fillMaxWidth(), shape = RoundedCornerShape(14.dp), color = MaterialTheme.colorScheme.surfaceContainerLow) {
        Row(Modifier.padding(12.dp), verticalAlignment = Alignment.CenterVertically) {
            CircularProgressIndicator(Modifier.size(22.dp), strokeWidth = 3.dp)
            Spacer(Modifier.width(12.dp))
            Column {
                Text(
                    stringResource(
                        R.string.mod_pumpbt_pair_wait,
                        stringResource(R.string.mod_pumpbt_duration, (sec / 60).toInt(), (sec % 60).toInt()),
                    ),
                    style = MaterialTheme.typography.titleSmall,
                )
                BtHint(stringResource(R.string.mod_pumpbt_pair_wait_hint))
            }
        }
    }
}
