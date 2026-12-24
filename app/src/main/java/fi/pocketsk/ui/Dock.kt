package fi.pocketsk.ui

import android.text.format.Formatter
import androidx.activity.compose.BackHandler
import androidx.annotation.DrawableRes
import androidx.annotation.StringRes
import androidx.compose.animation.AnimatedContent
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.togetherWith
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Badge
import androidx.compose.material3.BadgeDefaults
import androidx.compose.material3.BadgedBox
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.NavigationBar
import androidx.compose.material3.NavigationBarItem
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.res.pluralStringResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.stateDescription
import androidx.compose.ui.unit.dp
import fi.pocketsk.BuildConfig
import fi.pocketsk.R
import fi.pocketsk.bridge.BridgeProtocol
import fi.pocketsk.install.UpdateOffer
import fi.pocketsk.power.PowerProfile
import fi.pocketsk.satellite.SatelliteJob
import fi.pocketsk.server.BackupJob
import fi.pocketsk.server.ServerState
import fi.pocketsk.update.AppUpdater

/**
 * The Dock's four places, in the bottom bar (docs/PLAN.md §8.1, §16 16): Home, what the server is
 * doing and its one action; Devices, what feeds it; Server, its versions, webapps, reach, data,
 * backups, log and reset; Phone, what the phone does for it.
 */
internal enum class Tab(@StringRes val label: Int, @DrawableRes val icon: Int) {
    HOME(R.string.tab_home, R.drawable.ic_tab_home),
    DEVICES(R.string.tab_devices, R.drawable.ic_tab_devices),
    SERVER(R.string.tab_server, R.drawable.ic_tab_server),
    PHONE(R.string.tab_phone, R.drawable.ic_tab_phone),
}

/** A page of its own, one subject each, opened from a row of [tab] or from a card on Home. */
internal enum class Page(val tab: Tab) {
    SENSORS(Tab.DEVICES),
    USB(Tab.DEVICES),
    BLUETOOTH(Tab.DEVICES),
    MAIN_SERVER(Tab.DEVICES),
    VERSIONS(Tab.SERVER),
    ACCESS(Tab.SERVER),
    DATA(Tab.SERVER),
    BACKUP(Tab.SERVER),
    LOG(Tab.SERVER),
    MISSING(Tab.SERVER),
    RESET(Tab.SERVER),
    WEBAPPS(Tab.SERVER),
    HELM(Tab.PHONE),
    POWER(Tab.PHONE),
    PERMISSIONS(Tab.PHONE),
    APP_UPDATE(Tab.PHONE),
}

/**
 * The Dock (docs/PLAN.md §8.1): the bottom bar's four tabs, each a short list, each row opening a
 * page with one subject on it. Back goes from a page to its tab, and from a tab to Home. A tab
 * with something in it that wants the owner ([Needs]) carries a dot, and the row that deals with
 * it is marked; Home stays the server's state and its one action alone, as the owner asked.
 */
@Composable
internal fun DockScreen(model: AppModel, actions: AppActions) {
    var tab by rememberSaveable { mutableStateOf(Tab.HOME) }
    var page by rememberSaveable { mutableStateOf<Page?>(null) }
    val open: (Page) -> Unit = {
        tab = it.tab
        page = it
    }
    BackHandler(enabled = page != null || tab != Tab.HOME) {
        if (page != null) page = null else tab = Tab.HOME
    }
    // npm's versions (a day's copy), so Home can say a newer server is out without a check by hand.
    LaunchedEffect(Unit) { actions.loadVersions(refresh = false) }
    val needs = Needs.list(needsInput(model))
    Scaffold(
        bottomBar = {
            NavigationBar(containerColor = MaterialTheme.colorScheme.surfaceContainerLow) {
                for (t in Tab.entries) {
                    val here = needs.filter { needTab(it) == t }
                    val trouble = here.any { !it.offer }
                    // Said with the tab's name, since a dot says nothing to a screen reader.
                    val says = if (here.isEmpty()) null else stringResource(if (trouble) R.string.tab_attention else R.string.tab_new)
                    NavigationBarItem(
                        modifier = Modifier.semantics { says?.let { stateDescription = it } },
                        selected = tab == t,
                        onClick = {
                            tab = t
                            page = null
                        },
                        icon = {
                            // Red is for trouble alone; an update or files waiting are only on offer.
                            BadgedBox(badge = { if (says != null) Badge(containerColor = if (trouble) BadgeDefaults.containerColor else MaterialTheme.colorScheme.primary) }) {
                                Icon(painterResource(t.icon), contentDescription = null)
                            }
                        },
                        label = { Text(stringResource(t.label)) },
                    )
                }
            }
        },
    ) { padding ->
        AnimatedContent(
            targetState = Place(tab, page),
            transitionSpec = { fadeIn() togetherWith fadeOut() },
            label = "dock",
        ) { place ->
            Column(
                modifier = Modifier.padding(padding).fillMaxSize().verticalScroll(rememberScrollState())
                    .padding(horizontal = 16.dp, vertical = 8.dp),
                verticalArrangement = Arrangement.spacedBy(16.dp),
            ) {
                val back = { page = null }
                when (val p = place.page) {
                    null -> when (place.tab) {
                        Tab.HOME -> HomeTab(model, actions, open)
                        Tab.DEVICES -> DevicesTab(model, needs, open)
                        Tab.SERVER -> ServerTab(model, needs, open)
                        Tab.PHONE -> PhoneTab(model, actions, needs, open)
                    }
                    Page.SENSORS -> SensorsPage(model, actions, back)
                    Page.USB -> UsbPage(model, actions, back)
                    Page.BLUETOOTH -> BluetoothPage(model, actions, back)
                    Page.MAIN_SERVER -> MainServerPage(model, actions, back)
                    Page.VERSIONS -> VersionsPage(model, actions, back)
                    Page.ACCESS -> AccessPage(model, actions, back)
                    Page.DATA -> DataPage(model, actions, back)
                    Page.BACKUP -> BackupPage(model, actions, back)
                    Page.LOG -> LogPage(model, actions, back)
                    Page.MISSING -> MissingPage(model, actions, back)
                    Page.RESET -> ResetPage(model, actions, back)
                    Page.WEBAPPS -> WebappsPage(model, actions, back)
                    Page.HELM -> HelmPage(model, actions, back)
                    Page.POWER -> PowerPage(model, actions, back)
                    Page.PERMISSIONS -> PermissionsPage(model, actions, back)
                    Page.APP_UPDATE -> AppUpdatePage(model, actions, back)
                }
            }
        }
    }
}

/** Where the Dock is: a tab, and the page open on it if any. */
private data class Place(val tab: Tab, val page: Page?)

/** The tab a need is dealt with on, which carries its dot in the bottom bar. */
private fun needTab(need: Needs.Need): Tab = when (need) {
    Needs.Need.GPS_RESTART, Needs.Need.USB_PERMISSION, Needs.Need.MAIN_SERVER -> Tab.DEVICES
    Needs.Need.SERVER_FAILED, Needs.Need.NO_SERVER, Needs.Need.CARD_MISSING, Needs.Need.MISSING_BUILDS,
    Needs.Need.SERVER_UPDATE, Needs.Need.INBOX -> Tab.SERVER
    Needs.Need.PERMISSIONS, Needs.Need.BATTERY, Needs.Need.PASSAGE_OVERLAY, Needs.Need.APP_UPDATE -> Tab.PHONE
}

/** The facts [Needs] decides from, as [AppModel] holds them now. */
internal fun needsInput(model: AppModel): Needs.Input {
    val slots = model.slots
    val storage = model.storage
    val satellite = model.satellite
    val p = model.permissions
    return Needs.Input(
        serverFailed = model.server is ServerState.Failed,
        // Unknown until the slots are read: nothing is asked for meanwhile.
        serverInstalled = slots == null || slots.liveVersion != null,
        idle = !model.busy,
        permissionsMissing = p.notifications == false || p.localNetwork == false,
        gpsRestart = p.location && model.locationHeld == false && model.server.isActive,
        usbWaiting = model.devices.any { it.kind == BridgeProtocol.USB && it.state == BridgeProtocol.Device.NEEDS_PERMISSION },
        cardMissing = storage?.chosen != null && storage.volumes.none { it.mounted && it.uuid == storage.chosen },
        mainServerTrouble = satellite is SatelliteJob.State.Ended ||
            (satellite as? SatelliteJob.State.Following)?.link?.needsOwner == true,
        missingBuilds = model.missingBuilds.isNotEmpty(),
        batteryRestricted = !p.batteryUnrestricted,
        passageNeedsOverlay = model.power == PowerProfile.PASSAGE && !model.nightAllowed,
        serverUpdate = serverOffer(model) != null,
        appUpdate = model.app is AppUpdater.State.Available,
        inboxFiles = storage?.inbox?.files ?: 0,
    )
}

/** The newer release of the server on offer, if npm has been asked and has one. */
internal fun serverOffer(model: AppModel) = model.slots?.let { slots ->
    (model.available as? Available.Loaded)?.let { UpdateOffer.pick(it.versions, slots.liveVersion, slots.history) }
}

/** Devices: what feeds the server, a row each with how it stands. */
@Composable
private fun DevicesTab(model: AppModel, needs: List<Needs.Need>, open: (Page) -> Unit) {
    TabHeader(stringResource(R.string.tab_devices))
    Note(stringResource(R.string.devices_intro))
    val usb = model.devices.filter { it.kind == BridgeProtocol.USB }
    val bluetooth = model.devices.filter { it.kind == BridgeProtocol.BLUETOOTH }
    val p = model.permissions
    RowGroup {
        val gpsRestart = p.location && model.locationHeld == false && model.server.isActive
        NavRow(
            stringResource(R.string.sensors_title),
            stringResource(
                when {
                    gpsRestart -> R.string.sensors_summary_no_gps_now
                    !p.location -> R.string.sensors_summary_no_gps
                    else -> R.string.sensors_summary
                },
            ),
            onClick = { open(Page.SENSORS) },
            alert = Needs.alert(needs, Needs.Row.SENSORS),
        )
        RowDivider()
        val waiting = usb.firstOrNull { it.state == BridgeProtocol.Device.NEEDS_PERMISSION }
        NavRow(
            stringResource(R.string.usb_title),
            when {
                waiting != null -> stringResource(R.string.usb_summary_waiting, waiting.name)
                !model.server.isActive -> stringResource(R.string.devices_summary_stopped)
                usb.isEmpty() -> stringResource(R.string.usb_summary_none)
                else -> pluralStringResource(R.plurals.usb_summary, usb.size, usb.size)
            },
            onClick = { open(Page.USB) },
            alert = Needs.alert(needs, Needs.Row.USB),
        )
        RowDivider()
        val open = bluetooth.count { it.state == BridgeProtocol.Device.OPEN }
        NavRow(
            stringResource(R.string.bluetooth_title),
            when {
                !p.bluetooth -> stringResource(R.string.bluetooth_summary_not_allowed)
                !model.server.isActive -> stringResource(R.string.devices_summary_stopped)
                bluetooth.isEmpty() -> stringResource(R.string.bluetooth_summary_none)
                else -> pluralStringResource(R.plurals.bluetooth_summary, bluetooth.size, open, bluetooth.size)
            },
            onClick = { open(Page.BLUETOOTH) },
        )
        RowDivider()
        val s = model.satellite
        NavRow(
            stringResource(R.string.dock_satellite_title),
            when (s) {
                is SatelliteJob.State.Following ->
                    stringResource(if (s.link?.needsOwner == true) R.string.main_summary_trouble else R.string.main_summary_following, s.name)
                is SatelliteJob.State.Asking -> stringResource(R.string.main_summary_asking, s.name)
                is SatelliteJob.State.Ended -> stringResource(R.string.main_summary_ended, s.name)
                SatelliteJob.State.Off ->
                    if (model.satelliteFound.isEmpty()) stringResource(R.string.main_summary_off)
                    else pluralStringResource(R.plurals.main_summary_found, model.satelliteFound.size, model.satelliteFound.size)
            },
            onClick = { open(Page.MAIN_SERVER) },
            alert = Needs.alert(needs, Needs.Row.MAIN_SERVER),
        )
    }
}

/** Server: its version, its webapps, who reaches it, where its data is, its backups, its log; the reset apart, last. */
@Composable
private fun ServerTab(model: AppModel, needs: List<Needs.Need>, open: (Page) -> Unit) {
    TabHeader(stringResource(R.string.tab_server))
    val slots = model.slots
    val offer = serverOffer(model)
    RowGroup {
        NavRow(
            stringResource(R.string.versions_title),
            when {
                model.installing -> installStateText(model.install)
                slots == null -> null
                slots.liveVersion == null -> stringResource(R.string.dock_nothing_live)
                offer != null -> stringResource(R.string.versions_summary_offer, slots.liveVersion, offer.text)
                model.available is Available.Loaded -> stringResource(R.string.versions_summary_current, slots.liveVersion)
                else -> slots.liveVersion
            },
            onClick = { open(Page.VERSIONS) },
            alert = Needs.alert(needs, Needs.Row.VERSIONS),
            accent = Needs.offered(needs, Needs.Row.VERSIONS),
        )
        RowDivider()
        val webapps = model.webapps
        NavRow(
            stringResource(R.string.dock_webapps_title),
            when {
                webapps == null -> null
                webapps.isEmpty() -> stringResource(R.string.webapps_summary_none)
                else -> webapps.joinToString(", ") { it.title }
            },
            onClick = { open(Page.WEBAPPS) },
        )
        RowDivider()
        NavRow(
            stringResource(R.string.access_title),
            stringResource(if (model.lanAccess) R.string.access_lan else R.string.access_phone),
            onClick = { open(Page.ACCESS) },
        )
        RowDivider()
        val storage = model.storage
        val missing = storage?.chosen != null && storage.volumes.none { it.mounted && it.uuid == storage.chosen }
        val inbox = storage?.inbox?.takeIf { it.files > 0 }
        NavRow(
            stringResource(R.string.data_title),
            when {
                storage == null -> null
                missing -> stringResource(R.string.dock_storage_missing, storage.chosenName ?: storage.chosen.orEmpty())
                // Files a computer copied over USB wait for the page's Take them in.
                inbox != null -> pluralStringResource(R.plurals.dock_inbox_waiting, inbox.files, inbox.files, Formatter.formatShortFileSize(LocalContext.current, inbox.bytes))
                storage.chosen == null -> stringResource(R.string.data_summary, stringResource(R.string.dock_storage_phone), freeText(storage.phoneFree))
                else -> storage.volumes.firstOrNull { it.uuid == storage.chosen }?.let {
                    stringResource(R.string.data_summary, it.name, freeText(it.free))
                }
            },
            onClick = { open(Page.DATA) },
            alert = Needs.alert(needs, Needs.Row.DATA),
            accent = Needs.offered(needs, Needs.Row.DATA),
        )
        RowDivider()
        NavRow(stringResource(R.string.backup_title), backupSummary(model.backup), onClick = { open(Page.BACKUP) })
        RowDivider()
        NavRow(
            stringResource(R.string.dock_log_title),
            stringResource(if (model.server is ServerState.Failed) R.string.log_summary_failed else R.string.log_summary),
            onClick = { open(Page.LOG) },
            alert = Needs.alert(needs, Needs.Row.LOG),
        )
        if (model.missingBuilds.isNotEmpty()) {
            RowDivider()
            NavRow(
                stringResource(R.string.dock_missing_title),
                pluralStringResource(R.plurals.missing_summary, model.missingBuilds.size, model.missingBuilds.size),
                onClick = { open(Page.MISSING) },
                alert = Needs.alert(needs, Needs.Row.MISSING_BUILDS),
            )
        }
    }
    RowGroup {
        NavRow(stringResource(R.string.reset_title), stringResource(R.string.reset_summary), onClick = { open(Page.RESET) }, danger = true)
    }
}

/** What the last backup or restore came to, in the Server tab's row. */
@Composable
private fun backupSummary(state: BackupJob.State?): String = when (state) {
    is BackupJob.State.Working -> stringResource(if (state.restore) R.string.dock_backup_restoring else R.string.dock_backup_saving)
    is BackupJob.State.Saved -> stringResource(R.string.backup_summary_saved)
    is BackupJob.State.Restored -> stringResource(R.string.backup_summary_restored)
    else -> stringResource(R.string.backup_summary)
}

/** Phone: what the phone does for the server, the helm screen and power first, its grants and its own update. */
@Composable
private fun PhoneTab(model: AppModel, actions: AppActions, needs: List<Needs.Need>, open: (Page) -> Unit) {
    TabHeader(stringResource(R.string.tab_phone))
    val night = model.night
    val p = model.permissions
    val toAllow = Needs.permissionsToAllow(p.notifications, p.localNetwork, p.location, p.fullScreen, p.batteryUnrestricted)
    RowGroup {
        NavRow(
            stringResource(R.string.dock_helm_title),
            when {
                !model.nightAllowed -> stringResource(R.string.helm_summary_not_allowed)
                else -> listOfNotNull(
                    if (night.filter) stringResource(R.string.helm_summary_filter, night.strength) else null,
                    if (night.dim) stringResource(R.string.helm_summary_dim, night.brightness) else null,
                    if (night.keepOn) stringResource(R.string.helm_summary_on) else null,
                ).joinToString(" · ").ifEmpty { stringResource(R.string.helm_summary_off) }
            },
            onClick = { open(Page.HELM) },
        )
        RowDivider()
        NavRow(
            stringResource(R.string.dock_power_title),
            stringResource(powerName(model.power)),
            onClick = { open(Page.POWER) },
            // Passage dims through the helm screen's overlay, which the phone has not allowed.
            alert = Needs.alert(needs, Needs.Row.POWER),
        )
        RowDivider()
        NavRow(
            stringResource(R.string.permissions_title),
            if (toAllow == 0) stringResource(R.string.permissions_summary_all) else pluralStringResource(R.plurals.permissions_summary, toAllow, toAllow),
            onClick = { open(Page.PERMISSIONS) },
            alert = Needs.alert(needs, Needs.Row.PERMISSIONS),
        )
        model.app?.let { app ->
            RowDivider()
            val available = app as? AppUpdater.State.Available
            NavRow(
                stringResource(R.string.dock_app_update_title),
                available?.let { stringResource(R.string.app_summary_offer, it.release.versionName) }
                    ?: stringResource(R.string.dock_app_installed, BuildConfig.VERSION_NAME),
                onClick = { open(Page.APP_UPDATE) },
                accent = Needs.offered(needs, Needs.Row.APP_UPDATE),
            )
        }
        // Google Play asks for it in the app too (docs/PLAY.md).
        if (BuildConfig.PLAY) {
            RowDivider()
            NavRow(stringResource(R.string.privacy_policy), stringResource(R.string.privacy_policy_summary), onClick = actions::openPrivacyPolicy)
        }
    }
    Note(stringResource(R.string.dock_app_version, BuildConfig.VERSION_NAME, BuildConfig.GIT_SHA))
}

/** A profile's name, as the Power page, its row and Home's helm strip say it. */
@StringRes
internal fun powerName(p: PowerProfile): Int = when (p) {
    PowerProfile.HARBOR -> R.string.dock_power_harbor
    PowerProfile.PASSAGE -> R.string.dock_power_passage
    PowerProfile.SAVER -> R.string.dock_power_saver
}
