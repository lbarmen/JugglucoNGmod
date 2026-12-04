package tk.glucodata.mod.iob

import java.util.Locale
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.selection.selectable
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.FilledTonalIconButton
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.RadioButton
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import tk.glucodata.R
import tk.glucodata.ui.components.CardPosition
import tk.glucodata.ui.components.SettingsItem
import tk.glucodata.ui.symbols.Symbols

/**
 * JugglucoNGmod: the pump window's active insulin rows (the owner's decisions 02.12). "Active insulin" - how the phone
 * computes it ([ModIobMode]): "as on the pump" or "by the app's insulin"; a tap opens the choice, a pick is saved
 * ([ModIobSettings]) and the number is computed again at once ([ModIob.modeChanged]). Under it, for "as on the pump"
 * only, "Active insulin time" - set as on the pump (2:00-8:00 by 15 min, 5:00 by default; [ModIobSettings.diaMinutes]),
 * with the hints of the active insulin part ([ModIob.status]): the time found from the pump's numbers when it differs
 * ("looks like X - check it on the pump") and the failed self-check ("does not match the pump"). With "by the app's
 * insulin" and upstream's journal off the first row says there is no number. The two rows are one group of upstream's
 * cards; the pump window puts it in its place.
 */
@Composable
internal fun ModIobModeRow() {
    val context = LocalContext.current
    var mode by remember { mutableStateOf(ModIobSettings(context).mode) }
    var dia by remember { mutableStateOf(ModIobSettings(context).diaMinutes) }
    val status by ModIob.status.collectAsState()
    var picking by rememberSaveable { mutableStateOf(false) }
    var pickingDia by rememberSaveable { mutableStateOf(false) }
    if (picking) {
        ModeDialog(mode, onPick = { m ->
            ModIobSettings(context).mode = m
            ModIob.modeChanged(context)
            mode = m
            picking = false
        }, onDismiss = { picking = false })
    }
    if (pickingDia) {
        DiaDialog(dia, status.fittedDia, status.checkFailed && status.checkedDia == dia, onSave = { m ->
            if (m != dia) {
                ModIobSettings(context).diaMinutes = m
                ModIob.diaChanged(context)
                dia = m
            }
            pickingDia = false
        }, onDismiss = { pickingDia = false })
    }
    Column(verticalArrangement = Arrangement.spacedBy(2.dp)) {
        // "by the app's insulin" with upstream's journal off has no number anywhere: the row says so (02.12)
        val noAppNumber = mode == ModIobMode.APP && status.journalOff
        val modeText = stringResource(if (mode == ModIobMode.PUMP) R.string.mod_iob_mode_pump else R.string.mod_iob_mode_app)
        SettingsItem(
            title = stringResource(R.string.mod_iob_mode),
            subtitle = if (noAppNumber) modeText + "\n" + stringResource(R.string.mod_iob_app_journal_off) else modeText,
            icon = Symbols.VaccinesFilled,
            iconTint = if (noAppNumber) MaterialTheme.colorScheme.error else MaterialTheme.colorScheme.primary,
            position = if (mode == ModIobMode.PUMP) CardPosition.TOP else CardPosition.SINGLE,
            onClick = { picking = true },
        )
        if (mode == ModIobMode.PUMP) {
            val lines = mutableListOf(stringResource(R.string.mod_iob_dia_value, hours(dia)))
            val failed = status.checkFailed && status.checkedDia == dia
            if (failed) lines += stringResource(R.string.mod_iob_dia_check_failed)
            ModIobCalc.hintDia(status.fittedDia, dia, failed)?.let {
                lines += stringResource(R.string.mod_iob_dia_looks_like, hours(it))
            }
            SettingsItem(
                title = stringResource(R.string.mod_iob_dia_title),
                subtitle = lines.joinToString("\n"),
                icon = Symbols.ScheduleFilled,
                iconTint = if (failed) MaterialTheme.colorScheme.error else MaterialTheme.colorScheme.primary,
                position = CardPosition.BOTTOM,
                onClick = { pickingDia = true },
            )
        }
    }
}

/** [minutes] as the pump shows the time: 5:00. */
private fun hours(minutes: Int): String = String.format(Locale.ROOT, "%d:%02d", minutes / 60, minutes % 60)

@Composable
private fun ModeDialog(mode: ModIobMode, onPick: (ModIobMode) -> Unit, onDismiss: () -> Unit) {
    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text(stringResource(R.string.mod_iob_mode)) },
        text = {
            Column(Modifier.verticalScroll(rememberScrollState())) {
                ModeOption(
                    selected = mode == ModIobMode.PUMP,
                    title = stringResource(R.string.mod_iob_mode_pump),
                    hint = stringResource(R.string.mod_iob_mode_pump_hint),
                    onClick = { onPick(ModIobMode.PUMP) },
                )
                ModeOption(
                    selected = mode == ModIobMode.APP,
                    title = stringResource(R.string.mod_iob_mode_app),
                    hint = stringResource(R.string.mod_iob_mode_app_hint),
                    onClick = { onPick(ModIobMode.APP) },
                )
                Spacer(Modifier.padding(top = 8.dp))
                Text(
                    stringResource(R.string.mod_iob_hint),
                    style = MaterialTheme.typography.bodyMedium,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
        },
        confirmButton = {
            // a tap on a way already chooses it: the only button closes (as the insulin dialog of the pump window)
            TextButton(onClick = onDismiss) { Text(stringResource(R.string.mod_carelink_close)) }
        },
    )
}

@Composable
private fun ModeOption(selected: Boolean, title: String, hint: String, onClick: () -> Unit) {
    Row(
        Modifier.fillMaxWidth().heightIn(min = 56.dp)
            .selectable(selected = selected, role = Role.RadioButton, onClick = onClick)
            .padding(vertical = 4.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        RadioButton(selected = selected, onClick = null)
        Spacer(Modifier.width(12.dp))
        Column {
            Text(title, style = MaterialTheme.typography.bodyLarge)
            Text(hint, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
        }
    }
}

/**
 * The active insulin time as on the pump: minus and plus by [ModIobCalc.DIA_STEP] within [ModIobCalc.DIA_MIN]..
 * [ModIobCalc.DIA_MAX], where it is on the pump, the time found from the pump's numbers [fitted] when it differs (a
 * hint: nothing is set by it). "Save" keeps the shown time.
 */
@Composable
private fun DiaDialog(dia: Int, fitted: Int?, checkFailed: Boolean, onSave: (Int) -> Unit, onDismiss: () -> Unit) {
    var value by rememberSaveable { mutableStateOf(dia) }
    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text(stringResource(R.string.mod_iob_dia_title)) },
        text = {
            Column(Modifier.verticalScroll(rememberScrollState())) {
                Row(
                    Modifier.fillMaxWidth().padding(vertical = 8.dp),
                    horizontalArrangement = Arrangement.Center,
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    FilledTonalIconButton(
                        onClick = { value = (value - ModIobCalc.DIA_STEP).coerceAtLeast(ModIobCalc.DIA_MIN) },
                        enabled = value > ModIobCalc.DIA_MIN,
                    ) {
                        Icon(Symbols.RemoveFilled, contentDescription = stringResource(R.string.mod_iob_dia_less))
                    }
                    Text(
                        hours(value),
                        style = MaterialTheme.typography.displaySmall,
                        textAlign = TextAlign.Center,
                        modifier = Modifier.widthIn(min = 120.dp).padding(horizontal = 16.dp),
                    )
                    FilledTonalIconButton(
                        onClick = { value = (value + ModIobCalc.DIA_STEP).coerceAtMost(ModIobCalc.DIA_MAX) },
                        enabled = value < ModIobCalc.DIA_MAX,
                    ) {
                        Icon(Symbols.AddFilled, contentDescription = stringResource(R.string.mod_iob_dia_more))
                    }
                }
                Text(
                    stringResource(R.string.mod_iob_dia_range),
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    textAlign = TextAlign.Center,
                    modifier = Modifier.fillMaxWidth(),
                )
                Spacer(Modifier.padding(top = 8.dp))
                Text(
                    stringResource(R.string.mod_iob_dia_where),
                    style = MaterialTheme.typography.bodyMedium,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
                // the failed self-check is for the saved time: for another one being picked - the usual rule
                val hint = ModIobCalc.hintDia(fitted, value, checkFailed && value == dia)
                if (hint != null) {
                    Spacer(Modifier.padding(top = 8.dp))
                    Text(
                        stringResource(R.string.mod_iob_dia_looks_like, hours(hint)),
                        style = MaterialTheme.typography.bodyMedium,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
                Spacer(Modifier.padding(top = 8.dp))
                Text(
                    stringResource(R.string.mod_iob_dia_check_hint),
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
        },
        confirmButton = {
            TextButton(onClick = { onSave(value) }) { Text(stringResource(R.string.mod_iob_save)) }
        },
        dismissButton = {
            TextButton(onClick = onDismiss) { Text(stringResource(R.string.mod_iob_cancel)) }
        },
    )
}
