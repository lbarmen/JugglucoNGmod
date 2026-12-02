package tk.glucodata.mod.iob

import java.util.Locale
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.selection.selectable
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.RadioButton
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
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
import androidx.compose.ui.unit.dp
import tk.glucodata.R
import tk.glucodata.ui.components.CardPosition
import tk.glucodata.ui.components.SettingsItem
import tk.glucodata.ui.symbols.Symbols

/**
 * JugglucoNGmod: the pump window's row "Active insulin" - how the phone computes it ([ModIobMode], the owner's decision
 * 02.12): "as on the pump" (with the active insulin time found from the pump's numbers, [ModIob.diaMinutes]) or "by the
 * app's insulin". A tap opens the choice; a pick is saved ([ModIobSettings]) and the number is computed again at once
 * ([ModIob.modeChanged]).
 */
@Composable
internal fun ModIobModeRow() {
    val context = LocalContext.current
    var mode by remember { mutableStateOf(ModIobSettings(context).mode) }
    var picking by rememberSaveable { mutableStateOf(false) }
    if (picking) {
        ModeDialog(mode, onPick = { m ->
            ModIobSettings(context).mode = m
            ModIob.modeChanged(context)
            mode = m
            picking = false
        }, onDismiss = { picking = false })
    }
    val subtitle = when (mode) {
        ModIobMode.PUMP -> {
            val dia = ModIob.diaMinutes()
            val time = if (dia != null) {
                stringResource(R.string.mod_iob_dia, String.format(Locale.ROOT, "%d:%02d", dia / 60, dia % 60))
            } else {
                stringResource(R.string.mod_iob_dia_unknown)
            }
            stringResource(R.string.mod_iob_mode_pump) + " · " + time
        }
        ModIobMode.APP -> stringResource(R.string.mod_iob_mode_app)
    }
    SettingsItem(
        title = stringResource(R.string.mod_iob_mode),
        subtitle = subtitle,
        icon = Symbols.VaccinesFilled,
        iconTint = MaterialTheme.colorScheme.primary,
        position = CardPosition.SINGLE,
        onClick = { picking = true },
    )
}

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
