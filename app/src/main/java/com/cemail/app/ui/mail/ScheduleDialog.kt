package com.cemail.app.ui.mail

import androidx.compose.foundation.verticalScroll
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.layout.heightIn
import com.ce.kit.ui.GlassDialogRow
import com.ce.kit.ui.GlassDialog
import com.ce.kit.ui.DateTimeDialog
import androidx.compose.foundation.layout.Column
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import com.cemail.app.R
import com.cemail.app.ui.icons.CemailIcons

/** "Send later": the same quick choices as Snooze, plus a date and time of the user's own. */
@Composable
fun ScheduleSendDialog(onPick: (Long) -> Unit, onDismiss: () -> Unit) {
    var picking by remember { mutableStateOf(false) }
    if (picking) {
        // The date and time of the user's own, in the Ce design. A time in the past would send it at once: it is moved
        // to a minute from now instead.
        DateTimeDialog(initial = null, onPick = { onPick(maxOf(it, System.currentTimeMillis() + 60_000)) }, onDismiss = { picking = false })
        return
    }
    GlassDialog(visible = true, title = stringResource(R.string.schedule_title), message = "", confirmLabel = null, onConfirm = {}, onDismiss = onDismiss) {
        Column(Modifier.heightIn(max = 420.dp).verticalScroll(rememberScrollState())) {
            SnoozeOption.entries.forEach { option ->
                GlassDialogRow(CemailIcons.Snooze, stringResource(option.label), { onPick(option.at(System.currentTimeMillis())) })
            }
            GlassDialogRow(CemailIcons.Snooze, stringResource(R.string.schedule_pick), { picking = true })
        }
    }
}
