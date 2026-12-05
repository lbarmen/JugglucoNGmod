package tk.glucodata.mod.pumpbt

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.material3.Button
import androidx.compose.material3.FilledTonalButton
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.lifecycle.repeatOnLifecycle
import kotlinx.coroutines.awaitCancellation
import tk.glucodata.R
import tk.glucodata.mod.pumpbt.ModBtHelperRules.Button as HelperButton
import tk.glucodata.mod.pumpbt.ModBtHelperRules.Kind
import tk.glucodata.mod.pumpbt.ModBtHelperRules.Verdict
import tk.glucodata.ui.components.CardPosition
import tk.glucodata.ui.components.SectionLabel
import tk.glucodata.ui.components.SettingsItem
import tk.glucodata.ui.symbols.Symbols
import java.util.Locale

/**
 * JugglucoNGmod, pump pairing insurance (Bluetooth helper, step 1): the pump window's section "Pairing insurance" with
 * one row, its own page and the row "Insurance check in 60 s" of "Diagnostics". State and actions - [ModBtHelper];
 * the decisions - [ModBtHelperRules]. Nothing shown in a build without the helper inside (not `mod`).
 */

/** Reads the helper's state again each time the window comes to the front (back from Android's install window). */
@Composable
private fun RefreshOnResume() {
    val context = LocalContext.current
    val owner = LocalLifecycleOwner.current
    LaunchedEffect(owner) {
        owner.lifecycle.repeatOnLifecycle(Lifecycle.State.RESUMED) {
            ModBtHelper.refresh(context)
            awaitCancellation()
        }
    }
}

/** The section of the main window, between the settings and "Diagnostics". */
@Composable
internal fun ModBtHelperSection(onOpen: () -> Unit) {
    RefreshOnResume()
    val s by ModBtHelper.state.collectAsStateWithLifecycle()
    if (s.kind == Kind.NONE) return
    SectionLabel(stringResource(R.string.mod_bthelper_section))
    SettingsItem(
        title = stringResource(R.string.mod_bthelper_item),
        subtitle = shortText(s),
        icon = Symbols.ShieldFilled,
        iconTint = if (s.kind == Kind.FOREIGN || s.kind == Kind.UPDATE) MaterialTheme.colorScheme.error else null,
        position = CardPosition.SINGLE,
        onClick = onOpen,
        trailingContent = { Chevron() },
    )
}

@Composable
private fun shortText(s: ModBtHelper.State): String = when (s.kind) {
    Kind.NOT_INSTALLED, Kind.NONE -> stringResource(R.string.mod_bthelper_short_not_installed)
    Kind.WORKS -> stringResource(R.string.mod_bthelper_short_works, s.installed ?: 0L)
    Kind.UPDATE -> stringResource(R.string.mod_bthelper_short_update)
    Kind.FOREIGN -> stringResource(R.string.mod_bthelper_short_foreign)
}

/** Whether "Diagnostics" shows the delayed check (an installed helper of ours). */
@Composable
internal fun modBtHelperDelayedShown(): Boolean {
    val s by ModBtHelper.state.collectAsStateWithLifecycle()
    return ModBtHelperRules.installedOurs(s.kind)
}

/** "Diagnostics": "Insurance check in 60 s" - press, lock the phone, put it away; the result goes to the journal. */
@Composable
internal fun ModBtHelperDelayedItem(position: CardPosition) {
    val context = LocalContext.current
    val s by ModBtHelper.state.collectAsStateWithLifecycle()
    val can = ModBtHelperRules.canCheck(s.kind, s.bluetoothOn) && !s.checking && s.delayedAtMs == null
    val subtitle = when {
        s.delayedAtMs != null -> stringResource(R.string.mod_bthelper_delayed_set, ModBtHelper.time(s.delayedAtMs!!))
        s.checking -> stringResource(R.string.mod_bthelper_checking)
        !s.bluetoothOn -> stringResource(R.string.mod_bthelper_bt_off)
        else -> stringResource(R.string.mod_bthelper_delayed_sub)
    }
    SettingsItem(
        title = stringResource(R.string.mod_bthelper_delayed_title),
        subtitle = subtitle,
        icon = Symbols.TimerFilled,
        position = position,
        onClick = if (can) ({ ModBtHelper.checkIn60s(context) }) else null,
    )
}

/** The page "Pairing insurance": what it is, the state, install / update / remove, the check and its last result. */
@Composable
internal fun ModBtHelperPage(onBack: () -> Unit) {
    RefreshOnResume()
    val context = LocalContext.current
    val s by ModBtHelper.state.collectAsStateWithLifecycle()
    PumpBtPageScaffold(stringResource(R.string.mod_bthelper_section), onBack) {
        Text(
            stringResource(R.string.mod_bthelper_explain),
            Modifier.padding(start = 4.dp, end = 4.dp, bottom = 12.dp),
            style = MaterialTheme.typography.bodyMedium,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
        )
        val rows = buildList {
            add(
                if (s.installed != null) stringResource(R.string.mod_bthelper_installed, s.installed!!)
                else stringResource(R.string.mod_bthelper_not_installed),
            )
            if (s.installed != null) {
                add(stringResource(if (s.ours) R.string.mod_bthelper_signature_ours else R.string.mod_bthelper_signature_foreign))
            }
            s.bundled?.let { add(stringResource(R.string.mod_bthelper_bundled, it)) }
        }
        Column(verticalArrangement = Arrangement.spacedBy(2.dp)) {
            rows.forEachIndexed { i, text ->
                SettingsItem(
                    title = text,
                    icon = when (i) {
                        0 -> Symbols.ShieldFilled
                        else -> if (s.installed != null && i == 1) Symbols.VerifiedUserFilled else Symbols.SystemUpdateFilled
                    },
                    iconTint = if (s.installed != null && i == 1 && !s.ours) MaterialTheme.colorScheme.error else MaterialTheme.colorScheme.primary,
                    position = btPosition(i, rows.size),
                )
            }
        }
        noteText(s)?.let { BtHint(it, Modifier.padding(top = 8.dp, start = 4.dp, end = 4.dp)) }
        Spacer(Modifier.height(16.dp))
        // no install or update while a check runs or waits: replacing the helper mid-cycle could leave Bluetooth off (critic 05.12)
        val busy = s.note == ModBtHelper.InstallNote.INSTALLING || s.checking || s.delayedAtMs != null
        when (ModBtHelperRules.button(s.kind)) {
            HelperButton.INSTALL, HelperButton.UPDATE -> Button(
                onClick = { ModBtHelper.install(context) },
                enabled = !busy,
                modifier = Modifier.fillMaxWidth(),
            ) {
                Icon(Symbols.DownloadFilled, contentDescription = null, Modifier.size(18.dp))
                Spacer(Modifier.width(8.dp))
                Text(
                    stringResource(
                        if (s.kind == Kind.UPDATE) R.string.mod_bthelper_update else R.string.mod_bthelper_install,
                    ),
                )
            }
            HelperButton.DELETE -> OutlinedButton(onClick = { ModBtHelper.uninstall(context) }, modifier = Modifier.fillMaxWidth()) {
                Icon(Symbols.DeleteFilled, contentDescription = null, Modifier.size(18.dp))
                Spacer(Modifier.width(8.dp))
                Text(stringResource(R.string.mod_bthelper_delete))
            }
            HelperButton.NONE -> {}
        }
        if (ModBtHelperRules.installedOurs(s.kind)) {
            if (ModBtHelperRules.button(s.kind) != HelperButton.NONE) Spacer(Modifier.height(8.dp))
            FilledTonalButton(
                onClick = { ModBtHelper.checkNow(context) },
                enabled = ModBtHelperRules.canCheck(s.kind, s.bluetoothOn) && !s.checking && s.delayedAtMs == null,
                modifier = Modifier.fillMaxWidth(),
            ) {
                Text(stringResource(R.string.mod_bthelper_check_now))
            }
            val hint = when {
                s.checking -> stringResource(R.string.mod_bthelper_checking)
                s.delayedAtMs != null -> stringResource(R.string.mod_bthelper_delayed_set, ModBtHelper.time(s.delayedAtMs!!))
                !s.bluetoothOn -> stringResource(R.string.mod_bthelper_bt_off)
                else -> null
            }
            hint?.let { BtHint(it, Modifier.padding(top = 8.dp, start = 4.dp, end = 4.dp)) }
            Spacer(Modifier.height(12.dp))
            Text(
                lastText(s.lastCheck),
                Modifier.padding(start = 4.dp, end = 4.dp),
                style = MaterialTheme.typography.bodyMedium,
                color = if (s.lastCheck == null || s.lastCheck.verdict == Verdict.OK || s.lastCheck.verdict == Verdict.OK_NO_PUMP) MaterialTheme.colorScheme.onSurface
                else MaterialTheme.colorScheme.error,
            )
        }
    }
}

@Composable
private fun noteText(s: ModBtHelper.State): String? = when (s.note) {
    ModBtHelper.InstallNote.NONE -> null
    ModBtHelper.InstallNote.NEED_PERMISSION -> stringResource(R.string.mod_bthelper_note_permission)
    ModBtHelper.InstallNote.INSTALLING -> stringResource(R.string.mod_bthelper_note_installing)
    ModBtHelper.InstallNote.WAITING_CONFIRM -> stringResource(R.string.mod_bthelper_note_confirm)
    ModBtHelper.InstallNote.INSTALLED -> if (s.kind == Kind.WORKS) stringResource(R.string.mod_bthelper_note_installed) else null
    ModBtHelper.InstallNote.FAILED -> stringResource(R.string.mod_bthelper_note_failed, s.noteDetail ?: "?")
}

private fun sec(ms: Long?): String = String.format(Locale.getDefault(), "%.1f", (ms ?: 0L) / 1000.0)

@Composable
private fun lastText(l: ModBtHelper.LastCheck?): String {
    if (l == null) return stringResource(R.string.mod_bthelper_last_none)
    val at = ModBtHelper.time(l.atMs)
    val main = when (l.verdict) {
        Verdict.OK -> stringResource(R.string.mod_bthelper_last_ok, at, sec(l.offAfterMs), sec(l.onAfterMs))
        Verdict.OK_NO_PUMP -> stringResource(R.string.mod_bthelper_last_ok_no_pump, at, sec(l.offAfterMs), sec(l.onAfterMs))
        Verdict.OK_BOND_LOST -> stringResource(R.string.mod_bthelper_last_bond_lost, at, sec(l.offAfterMs), sec(l.onAfterMs))
        Verdict.NOT_OFF -> stringResource(R.string.mod_bthelper_last_not_off, at)
        Verdict.NOT_ON -> stringResource(R.string.mod_bthelper_last_not_on, at)
        Verdict.REFUSED -> stringResource(R.string.mod_bthelper_last_refused, at)
        Verdict.BUSY -> stringResource(R.string.mod_bthelper_last_busy, at)
        Verdict.NO_BLUETOOTH -> stringResource(R.string.mod_bthelper_last_no_bluetooth, at)
        Verdict.WAS_OFF -> stringResource(R.string.mod_bthelper_last_was_off, at)
        Verdict.NOT_OURS -> stringResource(R.string.mod_bthelper_last_not_ours, at)
        Verdict.NO_ANSWER -> stringResource(R.string.mod_bthelper_last_no_answer, at)
    }
    return if (l.helperNewer) main + "\n" + stringResource(R.string.mod_bthelper_newer) else main
}
