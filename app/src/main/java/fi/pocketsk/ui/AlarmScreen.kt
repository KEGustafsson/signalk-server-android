package fi.pocketsk.ui

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import fi.pocketsk.R
import fi.pocketsk.bridge.AlarmBook
import fi.pocketsk.bridge.BridgeProtocol.Alarm
import fi.pocketsk.bridge.PhoneAlarm

/**
 * The alarm screen: the most urgent alarm large, with its Silence right under it, as big as a
 * thumb on a moving boat needs; the others below it; and Hide, which leaves the alarm ringing and
 * says so. Also the Dock's alarms card, in [AlarmRows].
 */
@Composable
internal fun AlarmScreen(view: AlarmBook.View, onSilence: (Alarm) -> Unit, onClose: () -> Unit, modifier: Modifier = Modifier) {
    Column(
        modifier = modifier.fillMaxWidth().verticalScroll(rememberScrollState()).padding(16.dp),
        verticalArrangement = Arrangement.spacedBy(24.dp),
    ) {
        view.head?.let { head ->
            val text = AlarmBook.text(head)
            val subject = AlarmBook.subject(head.path)
            Text(
                PhoneAlarm.stateLabel(LocalContext.current, head.state),
                style = MaterialTheme.typography.displaySmall,
                color = MaterialTheme.colorScheme.error,
            )
            Text(text, style = MaterialTheme.typography.headlineMedium)
            if (subject != text) Text(subject, style = MaterialTheme.typography.bodyLarge)
            SilenceControl(view, head, onSilence, large = true)
        }
        for (a in view.alarms.drop(1)) {
            Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                Text(alarmLine(a), style = MaterialTheme.typography.titleMedium)
                SilenceControl(view, a, onSilence)
            }
        }
        OutlinedButton(onClick = onClose, modifier = Modifier.fillMaxWidth().heightIn(min = 56.dp)) {
            Text(stringResource(if (view.ring) R.string.alarm_hide else R.string.alarm_close))
        }
    }
}

/** Every alarm with its Silence, or a word on where it is silenced. */
@Composable
internal fun AlarmRows(view: AlarmBook.View, onSilence: (Alarm) -> Unit) {
    for (a in view.alarms) {
        Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
            Text(alarmLine(a))
            SilenceControl(view, a, onSilence)
        }
    }
}

/**
 * An alarm's Silence (or Acknowledge) while there is something to do about it, and where it is
 * quiet: on this phone alone, or on the boat's other screens too. [large] is the alarm screen's
 * head, which also says what the button does; once the alarm is quiet the button steps back, what
 * it still offers (asking the server again, an Acknowledge) no longer being the urgent thing.
 */
@Composable
private fun SilenceControl(view: AlarmBook.View, alarm: Alarm, onSilence: (Alarm) -> Unit, large: Boolean = false) {
    Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
        val hush = view.hush(alarm)
        val action = stringResource(PhoneAlarm.actionLabel(alarm))
        val wide = if (large) Modifier.fillMaxWidth() else Modifier
        when {
            hush == AlarmBook.Hush.NONE -> Button(
                onClick = { onSilence(alarm) },
                colors = ButtonDefaults.buttonColors(
                    containerColor = MaterialTheme.colorScheme.error,
                    contentColor = MaterialTheme.colorScheme.onError,
                ),
                modifier = if (large) wide.heightIn(min = 88.dp) else wide,
            ) {
                Text(action, style = if (large) MaterialTheme.typography.headlineMedium else MaterialTheme.typography.labelLarge)
            }
            alarm.action != null -> OutlinedButton(onClick = { onSilence(alarm) }, modifier = wide) {
                Text(if (hush == AlarmBook.Hush.ASKED || hush == AlarmBook.Hush.UNSEEN) stringResource(R.string.alarm_ask_again) else action)
            }
        }
        val says = when (hush) {
            AlarmBook.Hush.NONE -> when {
                !large -> null
                alarm.action == Alarm.SILENCE -> R.string.alarm_silence_what
                alarm.action == Alarm.ACKNOWLEDGE -> R.string.alarm_acknowledge_what
                else -> R.string.alarm_silence_here_what
            }
            AlarmBook.Hush.HERE -> R.string.alarm_quiet_here
            AlarmBook.Hush.ASKED -> R.string.alarm_quiet_asked
            AlarmBook.Hush.MAIN -> R.string.alarm_quiet_main
            AlarmBook.Hush.OWN -> R.string.alarm_quiet_own
            AlarmBook.Hush.EVERYWHERE -> R.string.alarm_quiet_everywhere
            AlarmBook.Hush.SERVER -> R.string.alarm_quiet_server
            AlarmBook.Hush.UNSEEN -> R.string.alarm_quiet_unseen
            AlarmBook.Hush.MAIN_UNSEEN -> R.string.alarm_quiet_main_unseen
        }
        says?.let { Text(stringResource(it), style = MaterialTheme.typography.bodyMedium) }
    }
}

@Composable
private fun alarmLine(a: Alarm): String =
    stringResource(R.string.alarm_line, PhoneAlarm.stateLabel(LocalContext.current, a.state), AlarmBook.text(a))
