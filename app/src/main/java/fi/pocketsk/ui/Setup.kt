package fi.pocketsk.ui

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Button
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import fi.pocketsk.R
import fi.pocketsk.install.InstallHistory
import fi.pocketsk.install.InstallManager
import fi.pocketsk.install.VersionChoices

/** The wizard's pages, in order (docs/PLAN.md §5.3). */
internal enum class SetupStep { WELCOME, VERSION, INSTALL, PERMISSIONS, DONE }

/**
 * The first-run wizard: what will be downloaded, which version, the install with its live log,
 * what the server needs from the phone, and the start. Shown until it has been finished once
 * ([AppActions.finishSetup]); an install already running when the screen comes back (a rotation,
 * the app reopened) is shown at once, rather than the welcome page, and one that finished while the
 * app was closed ([installed]) is followed by what the server needs.
 */
@Composable
internal fun SetupScreen(model: AppModel, actions: AppActions, installed: Boolean, modifier: Modifier = Modifier) {
    var step by rememberSaveable {
        mutableStateOf(
            when {
                model.installing -> SetupStep.INSTALL
                installed -> SetupStep.PERMISSIONS
                else -> SetupStep.WELCOME
            },
        )
    }
    Column(
        modifier = modifier.fillMaxWidth().verticalScroll(rememberScrollState()).padding(16.dp),
        verticalArrangement = Arrangement.spacedBy(16.dp),
    ) {
        Text(stringResource(R.string.setup_title), style = MaterialTheme.typography.headlineSmall)
        // Where in the wizard the owner is, so its length is known from its first page.
        val steps = SetupStep.entries.size
        LinearProgressIndicator(progress = { (step.ordinal + 1f) / steps }, modifier = Modifier.fillMaxWidth())
        Note(stringResource(R.string.setup_step, step.ordinal + 1, steps))
        when (step) {
            SetupStep.WELCOME -> WelcomePage(onNext = { step = SetupStep.VERSION })
            SetupStep.VERSION -> VersionPage(model, actions, onInstall = { step = SetupStep.INSTALL })
            SetupStep.INSTALL -> InstallPage(
                model,
                onBack = { step = SetupStep.VERSION },
                onNext = { step = SetupStep.PERMISSIONS },
            )
            SetupStep.PERMISSIONS -> Section(stringResource(R.string.setup_permissions_title)) {
                Text(stringResource(R.string.setup_permissions_text))
                // Android 17 asks for it; before, nothing has to be allowed for the boat's network.
                if (model.permissions.localNetwork != null) Text(stringResource(R.string.setup_permissions_nearby))
                PermissionRows(model.permissions, actions)
                Button(onClick = { step = SetupStep.DONE }) { Text(stringResource(R.string.setup_next)) }
            }
            SetupStep.DONE -> Section(stringResource(R.string.setup_done_title)) {
                Text(stringResource(R.string.setup_done_text))
                Button(onClick = { actions.finishSetup(startServer = true) }) { Text(stringResource(R.string.setup_done_start)) }
                TextButton(onClick = { actions.finishSetup(startServer = false) }) { Text(stringResource(R.string.setup_done_later)) }
            }
        }
    }
}

@Composable
private fun WelcomePage(onNext: () -> Unit) {
    Section(stringResource(R.string.setup_welcome_title)) {
        Text(stringResource(R.string.setup_welcome_text))
        Button(onClick = onNext) { Text(stringResource(R.string.setup_next)) }
    }
}

/**
 * Which version: the latest release and its Install, since that is what nearly everyone wants;
 * "Another version" opens the whole choice ([VersionChooser]): npm's list, the beta and test
 * releases among it when asked for, a `.tgz` made by `npm pack` on any computer (docs/PLAN.md
 * §5.1), or the web address of a build.
 */
@Composable
private fun VersionPage(model: AppModel, actions: AppActions, onInstall: () -> Unit) {
    val history = model.slots?.history ?: InstallHistory()
    val install = { source: InstallManager.Source, allowBad: Boolean ->
        actions.install(source, allowBad)
        onInstall()
    }
    var choosing by rememberSaveable { mutableStateOf(false) }
    Section(stringResource(R.string.setup_version_title)) {
        if (choosing) {
            VersionChooser(model, actions, live = null, kept = null, history = history, onInstall = install)
        } else {
            LaunchedEffect(Unit) { actions.loadVersions(refresh = false) }
            AskingVersions(model, actions)
            val latest = (model.available as? Available.Loaded)
                ?.let { VersionChoices.default(VersionChoices.list(it.versions, prereleases = false, live = null, kept = null, history = history)) }?.version?.text
            latest?.let {
                Text(stringResource(R.string.setup_version_latest, it))
                Button(onClick = { install(InstallManager.Source.Registry(it), false) }, enabled = !model.busy, modifier = Modifier.fillMaxWidth()) {
                    Text(stringResource(R.string.dock_install, it))
                }
            }
            TextButton(onClick = { choosing = true }) { Text(stringResource(R.string.setup_version_other)) }
        }
    }
}

/**
 * The install with its live log; on to the permissions once it is live, back to the choice if it
 * failed. A page with no install running and none ended here is one whose install never began (a
 * backup, a reset or the app's update was under way, and it was refused) or whose process ended
 * with the app closed during it, the page coming back with the screen's saved state alone: it
 * says so and goes back to the choice, or on when a server made it live after all, rather than
 * wait for an install that will never report.
 */
@Composable
private fun InstallPage(model: AppModel, onBack: () -> Unit, onNext: () -> Unit) {
    val state = model.install
    val ended = state is InstallManager.State.Done || state is InstallManager.State.Failed
    val live = model.slots?.liveVersion
    Section(stringResource(R.string.setup_install_title)) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            if (model.installing) CircularProgressIndicator(modifier = Modifier.padding(end = 12.dp))
            Text(
                when {
                    model.installing || ended -> installStateText(state)
                    live != null -> stringResource(R.string.setup_install_done, live)
                    else -> stringResource(R.string.setup_install_not_running)
                },
            )
        }
        if (model.needsApp) Note(stringResource(R.string.stay_in_app))
        installTail(state).takeIf { it.isNotEmpty() }?.let { LogText(it.lines().takeLast(TAIL_LINES).joinToString("\n")) }
        when {
            model.installing -> Unit
            state is InstallManager.State.Done -> Button(onClick = onNext) { Text(stringResource(R.string.setup_next)) }
            state is InstallManager.State.Failed -> OutlinedButton(onClick = onBack) { Text(stringResource(R.string.setup_back)) }
            live != null -> Button(onClick = onNext) { Text(stringResource(R.string.setup_next)) }
            else -> OutlinedButton(onClick = onBack) { Text(stringResource(R.string.setup_back)) }
        }
    }
}

private const val TAIL_LINES = 40
