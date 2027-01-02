// SPDX-License-Identifier: Apache-2.0
package komikun.vpn.ui

import android.Manifest
import android.content.Context
import android.content.Intent
import android.net.Uri
import android.provider.OpenableColumns
import android.provider.Settings
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.layout.Column
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.ReadOnlyComposable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.platform.LocalContext
import androidx.lifecycle.DefaultLifecycleObserver
import androidx.lifecycle.LifecycleOwner
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import dev.icerock.moko.resources.StringResource
import eu.kanade.presentation.more.settings.Preference
import eu.kanade.presentation.more.settings.screen.SearchableSettings
import eu.kanade.presentation.more.settings.widget.SwitchPreferenceWidget
import eu.kanade.presentation.more.settings.widget.TextPreferenceWidget
import eu.kanade.tachiyomi.util.system.startActivityOrToast
import komikun.network.KunRouteTarget
import komikun.vpn.config.ConfigProcessor
import komikun.vpn.model.VpnException
import komikun.vpn.model.VpnFailure
import komikun.vpn.policy.SystemVpnPolicy
import komikun.vpn.prefs.VpnPreferences
import komikun.vpn.profile.VpnProfileMetadata
import komikun.vpn.profile.VpnProfileRepository
import komikun.vpn.tunnel.TunnelPhase
import komikun.webview.VpnWebRtcMitigationState
import komikun.webview.VpnWebRtcMitigationStatus
import kotlinx.coroutines.launch
import kotlinx.serialization.Serializable
import mihon.app.di.appGraph
import tachiyomi.core.common.util.lang.withIOContext
import tachiyomi.i18n.MR
import tachiyomi.i18n.kun.KUNMR
import tachiyomi.presentation.core.i18n.stringResource
import tachiyomi.presentation.core.util.collectAsState

/** Idle-timeout choices offered in the picker (all within [VpnPreferences.IDLE_TIMEOUT_MIN]..MAX). */
private val IDLE_TIMEOUT_CHOICES = listOf(30, 60, 90, 120, 180, 300)

/** Minimum-hold choices offered in the picker (all within [VpnPreferences.MIN_HOLD_MIN]..MAX). */
private val MIN_HOLD_CHOICES = listOf(0, 5, 15, 30, 60)

/** Internal marker: the selected/imported config exceeds the repository's import cap. */
private object VpnImportTooLarge : Exception()

/** Builds a localized message for a failure without ever surfacing its raw text. */
private fun failureMessage(failure: VpnFailure?): VpnMessage =
    VpnMessage(vpnFailureResource(failure))

/** Display name of a SAF document, with a trailing `.conf`/`.txt` stripped (case-insensitive). */
private fun importDisplayName(context: Context, uri: Uri): String? {
    val fromColumn = runCatching {
        context.contentResolver.query(uri, arrayOf(OpenableColumns.DISPLAY_NAME), null, null, null)
            ?.use { cursor -> if (cursor.moveToFirst()) cursor.getString(0) else null }
    }.getOrNull()
    return (fromColumn ?: uri.lastPathSegment)?.let { raw ->
        when {
            raw.endsWith(".conf", ignoreCase = true) -> raw.dropLast(".conf".length)
            raw.endsWith(".txt", ignoreCase = true) -> raw.dropLast(".txt".length)
            else -> raw
        }.ifBlank { null }
    }
}

/**
 * In-app VPN settings: a stateless [SearchableSettings] like `SettingsOcrScreen`, built from the
 * graph-scoped [komikun.vpn.VpnController] and rendered from [getPreferences], with the dialogs
 * and activity result flows hosted inside it.
 *
 * The tunnel is a userspace local proxy (no `VpnService`, no VPN slot, no consent dialog, no
 * foreign-VPN replacement flow): connect/disconnect go straight through the controller, profile
 * selection is manual and one tunnel/profile is active at a time. Every mutating action goes
 * through a controller method so the routing generations are refreshed and cached clients never
 * cross routes.
 */
@Serializable
data object SettingsVpnScreen : SearchableSettings {

    @ReadOnlyComposable
    @Composable
    override fun getTitleRes(): StringResource = KUNMR.strings.pref_category_vpn

    @Composable
    override fun getPreferences(): List<Preference> {
        val context = LocalContext.current
        val controller = remember { context.appGraph.vpnController }
        val preferences = controller.preferences
        val scope = rememberCoroutineScope()

        val tunnelState by controller.state.collectAsStateWithLifecycle()
        val systemVpnActive by controller.systemVpnActive.collectAsStateWithLifecycle()
        val featureEnabled by preferences.enabled.collectAsState()
        val webrtcMitigationState by VpnWebRtcMitigationStatus.state.collectAsStateWithLifecycle()

        // Profile list + a refresh counter: every mutation (import/rename/delete/select) bumps it
        // so the rows below re-read the repository.
        var profilesRefresh by remember { mutableStateOf(0) }
        val profiles = remember(profilesRefresh, controller) { controller.listProfiles() }
        val activeProfileId = remember(profilesRefresh, controller) { controller.activeProfileId() }

        // Which profiles' encrypted blobs cannot be decrypted. `isProfileReadable` decrypts and
        // re-parses every blob, so it runs off the main thread and only when the list changes.
        var unreadableProfileIds by remember { mutableStateOf<Set<String>>(emptySet()) }
        LaunchedEffect(profiles, controller) {
            unreadableProfileIds = withIOContext {
                profiles.filterNot { controller.isProfileReadable(it.id) }.map { it.id }.toSet()
            }
        }

        // --- Messages and action state ------------------------------------------------------

        var statusMessage by remember { mutableStateOf<VpnMessage?>(null) }
        var enablingBusy by remember { mutableStateOf(false) }
        var tunnelActionBusy by remember { mutableStateOf(false) }
        // Set when an explicit Connect hit LOCAL_NETWORK_PERMISSION_REQUIRED: a grant from the
        // resulting system prompt replays Connect exactly once, and a denial clears it. Saved
        // across configuration changes so rotating while the permission dialog is open keeps
        // the pending replay.
        var pendingConnectAfterPermission by rememberSaveable { mutableStateOf(false) }
        var localNetworkPermissionState by remember(controller) {
            mutableStateOf(controller.localNetworkPermissionState())
        }
        // Assigned to the launcher below; connectNow() calls it only on the user-initiated
        // Connect path after the manager rejects a local-network endpoint.
        var requestLocalNetworkPermission: () -> Unit = {}

        // Returning from Android Settings (grant or revocation) re-evaluates the manager: a
        // revoked grant retires a live local-network tunnel fail-closed, a grant clears the
        // prior permission failure. Never prompts by itself.
        val lifecycleOwner = LocalLifecycleOwner.current
        DisposableEffect(lifecycleOwner.lifecycle, controller) {
            val observer = object : DefaultLifecycleObserver {
                override fun onResume(owner: LifecycleOwner) {
                    scope.launch {
                        // Best effort: a long transition can refuse the refresh
                        // (TUNNEL_SWITCHING); never crash the screen, still update the state.
                        runCatching { controller.refreshLocalNetworkPermission() }
                        localNetworkPermissionState = controller.localNetworkPermissionState()
                    }
                }
            }
            lifecycleOwner.lifecycle.addObserver(observer)
            onDispose { lifecycleOwner.lifecycle.removeObserver(observer) }
        }

        fun connectNow(allowPermissionRequest: Boolean = true) {
            if (tunnelActionBusy) return
            tunnelActionBusy = true
            scope.launch {
                try {
                    controller.connect()
                    statusMessage = null
                    pendingConnectAfterPermission = false
                } catch (e: VpnException) {
                    statusMessage = failureMessage(e.failure)
                    if (e.failure == VpnFailure.LOCAL_NETWORK_PERMISSION_REQUIRED) {
                        if (allowPermissionRequest) {
                            // Only the explicit Connect tap reaches here; request the permission
                            // from this user-initiated path and replay Connect once if granted.
                            pendingConnectAfterPermission = true
                            requestLocalNetworkPermission()
                        } else {
                            // The one post-grant replay still failed: do not prompt again, just
                            // clear pending and keep the localized failure/settings link visible.
                            pendingConnectAfterPermission = false
                        }
                    }
                } catch (e: Exception) {
                    statusMessage = failureMessage(null)
                } finally {
                    tunnelActionBusy = false
                }
            }
        }

        fun disconnectNow() {
            if (tunnelActionBusy) return
            tunnelActionBusy = true
            scope.launch {
                try {
                    controller.disconnect()
                } catch (e: VpnException) {
                    statusMessage = failureMessage(e.failure)
                } catch (e: Exception) {
                    statusMessage = failureMessage(null)
                } finally {
                    tunnelActionBusy = false
                }
            }
        }

        val canConnect = featureEnabled &&
            !tunnelActionBusy &&
            tunnelState.phase != TunnelPhase.UP &&
            tunnelState.phase != TunnelPhase.STARTING &&
            tunnelState.phase != TunnelPhase.DRAINING
        val canDisconnect = featureEnabled &&
            !tunnelActionBusy &&
            (tunnelState.phase == TunnelPhase.UP || tunnelState.phase == TunnelPhase.STARTING)

        // --- Import (file + paste) ----------------------------------------------------------

        fun importPaste(rawText: String) {
            if (rawText.toByteArray(Charsets.UTF_8).size > VpnProfileRepository.MAX_IMPORT_BYTES) {
                statusMessage = VpnMessage(KUNMR.strings.vpn_import_too_large)
                return
            }
            scope.launch {
                val outcome = withIOContext {
                    runCatching { controller.importConfig(rawText, null) }
                }
                outcome.fold(
                    onSuccess = { result ->
                        statusMessage = VpnMessage(KUNMR.strings.vpn_import_success, listOf(result.profile.name))
                        profilesRefresh++
                    },
                    onFailure = { e ->
                        statusMessage = if (e is VpnException) failureMessage(e.failure) else failureMessage(null)
                    },
                )
            }
        }

        fun importFromFile(uri: Uri) {
            scope.launch {
                val outcome = withIOContext {
                    runCatching {
                        // Bounded read: one byte past the repository cap is enough to reject
                        // oversized files without pulling them into memory. The cap is the
                        // repository's own constant, not a private duplicate.
                        val maxBytes = VpnProfileRepository.MAX_IMPORT_BYTES
                        val bytes = context.contentResolver.openInputStream(uri)?.use { input ->
                            val buffer = ByteArray(maxBytes + 1)
                            var total = 0
                            while (total < buffer.size) {
                                val read = input.read(buffer, total, buffer.size - total)
                                if (read < 0) break
                                total += read
                            }
                            buffer.copyOf(total)
                        } ?: error("Cannot open the selected file")
                        if (bytes.size > maxBytes) {
                            throw VpnImportTooLarge
                        }
                        controller.importConfig(bytes.decodeToString(), importDisplayName(context, uri))
                    }
                }
                outcome.fold(
                    onSuccess = { result ->
                        statusMessage = VpnMessage(KUNMR.strings.vpn_import_success, listOf(result.profile.name))
                        profilesRefresh++
                    },
                    onFailure = { e ->
                        statusMessage = when (e) {
                            is VpnImportTooLarge -> VpnMessage(KUNMR.strings.vpn_import_too_large)
                            is VpnException -> failureMessage(e.failure)
                            else -> failureMessage(null)
                        }
                    },
                )
            }
        }

        val fileLauncher = rememberLauncherForActivityResult(
            ActivityResultContracts.OpenDocument(),
        ) { uri: Uri? ->
            if (uri != null) {
                importFromFile(uri)
            }
        }

        val localNetworkPermissionLauncher = rememberLauncherForActivityResult(
            ActivityResultContracts.RequestPermission(),
        ) { granted: Boolean ->
            scope.launch {
                // Best effort: never crash the launcher callback on a refused refresh.
                runCatching { controller.refreshLocalNetworkPermission() }
                localNetworkPermissionState = controller.localNetworkPermissionState()
                if (granted) {
                    statusMessage = null
                    if (pendingConnectAfterPermission) {
                        pendingConnectAfterPermission = false
                        // Replay the pending connect exactly once; this call may not prompt
                        // again, so a still-refused endpoint shows the localized failure and the
                        // Settings link instead of looping back into the permission dialog.
                        connectNow(allowPermissionRequest = false)
                    }
                } else {
                    // Denial: no tunnel start, clear the pending retry and show the localized
                    // permission failure (the Settings action stays available in the row).
                    pendingConnectAfterPermission = false
                    statusMessage = failureMessage(VpnFailure.LOCAL_NETWORK_PERMISSION_REQUIRED)
                }
            }
        }
        requestLocalNetworkPermission = {
            localNetworkPermissionLauncher.launch(Manifest.permission.ACCESS_LOCAL_NETWORK)
        }

        var showPasteDialog by remember { mutableStateOf(false) }
        var pasteText by remember { mutableStateOf("") }

        // --- Profile dialogs ----------------------------------------------------------------

        var profileActionsFor by remember { mutableStateOf<String?>(null) }
        var renameTarget by remember { mutableStateOf<VpnProfileMetadata?>(null) }
        var renameText by remember { mutableStateOf("") }
        var renameInvalid by remember { mutableStateOf(false) }
        var deleteTarget by remember { mutableStateOf<VpnProfileMetadata?>(null) }

        // --- Network / behaviour state ------------------------------------------------------

        var showDnsDialog by remember { mutableStateOf(false) }
        var dnsText by remember { mutableStateOf("") }
        var dnsInvalid by remember { mutableStateOf(false) }
        var showMtuDialog by remember { mutableStateOf(false) }
        var mtuText by remember { mutableStateOf("") }
        var mtuInvalid by remember { mutableStateOf(false) }

        var systemVpnBlock by remember(controller) {
            mutableStateOf(controller.preferences.systemVpnPolicy() == SystemVpnPolicy.BLOCK_WHEN_VPN_ACTIVE)
        }
        var webViewTunneling by remember(controller) { mutableStateOf(controller.webViewTunneling()) }
        var webRtcMitigation by remember(controller) { mutableStateOf(controller.webRtcMitigation()) }

        val targetOrder = remember {
            listOf(
                KunRouteTarget.SYNC_YOMI,
                KunRouteTarget.SYNC_WEBDAV,
                KunRouteTarget.OCR_MODELS,
                KunRouteTarget.DICTIONARY_AUDIO,
            )
        }
        var targetToggles by remember(controller) {
            mutableStateOf(targetOrder.associateWith { controller.isTargetTunnelEnabled(it) })
        }

        val idleTimeoutRaw by preferences.idleTimeoutSecondsRaw.collectAsState()
        val idleTimeout = remember(idleTimeoutRaw) {
            val clamped = idleTimeoutRaw.coerceIn(
                VpnPreferences.IDLE_TIMEOUT_MIN,
                VpnPreferences.IDLE_TIMEOUT_MAX,
            )
            if (clamped in IDLE_TIMEOUT_CHOICES) clamped else VpnPreferences.IDLE_TIMEOUT_DEFAULT
        }
        val minHoldRaw by preferences.minHoldSecondsRaw.collectAsState()
        val minHold = remember(minHoldRaw) {
            val clamped = minHoldRaw.coerceIn(
                VpnPreferences.MIN_HOLD_MIN,
                VpnPreferences.MIN_HOLD_MAX,
            )
            if (clamped in MIN_HOLD_CHOICES) clamped else VpnPreferences.MIN_HOLD_DEFAULT
        }

        // --- Status text --------------------------------------------------------------------

        val phaseLabel = when (tunnelState.phase) {
            TunnelPhase.IDLE -> stringResource(KUNMR.strings.vpn_status_idle)
            TunnelPhase.STARTING -> stringResource(KUNMR.strings.vpn_status_starting)
            TunnelPhase.UP -> stringResource(KUNMR.strings.vpn_status_up)
            TunnelPhase.DRAINING -> stringResource(KUNMR.strings.vpn_status_draining)
            TunnelPhase.DOWN -> stringResource(KUNMR.strings.vpn_status_down)
            TunnelPhase.ERROR -> stringResource(KUNMR.strings.vpn_status_error)
        }
        val upProfileName = tunnelState.profileName
        val statusDetail = when {
            tunnelState.phase == TunnelPhase.ERROR -> {
                val failure = VpnFailure.entries.firstOrNull {
                    it.name == tunnelState.lastFailureCode
                }
                stringResource(vpnFailureResource(failure))
            }
            tunnelState.phase == TunnelPhase.UP && upProfileName != null ->
                stringResource(KUNMR.strings.vpn_status_profile, upProfileName)
            tunnelState.phase == TunnelPhase.DOWN ->
                stringResource(KUNMR.strings.vpn_status_disconnected_hint)
            else -> null
        }
        val statusSubtitle = buildString {
            append(phaseLabel)
            if (statusDetail != null) {
                append('\n')
                append(statusDetail)
            }
        }

        val idleEntries = IDLE_TIMEOUT_CHOICES.associate {
            it.toString() to stringResource(KUNMR.strings.vpn_seconds, it)
        }
        val minHoldEntries = MIN_HOLD_CHOICES.associate {
            if (it == 0) {
                it.toString() to stringResource(KUNMR.strings.vpn_min_hold_none)
            } else {
                it.toString() to stringResource(KUNMR.strings.vpn_seconds, it)
            }
        }
        val targetTitles = mapOf(
            KunRouteTarget.SYNC_YOMI to (
                stringResource(KUNMR.strings.vpn_target_sync_yomi) to
                    stringResource(KUNMR.strings.vpn_target_sync_yomi_summary)
                ),
            KunRouteTarget.SYNC_WEBDAV to (
                stringResource(KUNMR.strings.vpn_target_sync_webdav) to
                    stringResource(KUNMR.strings.vpn_target_sync_webdav_summary)
                ),
            KunRouteTarget.OCR_MODELS to (
                stringResource(KUNMR.strings.vpn_target_ocr_models) to
                    stringResource(KUNMR.strings.vpn_target_ocr_models_summary)
                ),
            KunRouteTarget.DICTIONARY_AUDIO to (
                stringResource(KUNMR.strings.vpn_target_dictionary_audio) to
                    stringResource(KUNMR.strings.vpn_target_dictionary_audio_summary)
                ),
        )

        // Local-network access status/actions. Loopback/public endpoints are never gated; the
        // permission is app-wide and required for LAN tunnel endpoints and direct LAN source URLs.
        val localNetworkStatus = when {
            !localNetworkPermissionState.enforced ->
                stringResource(KUNMR.strings.vpn_local_network_permission_not_required)
            localNetworkPermissionState.granted ->
                stringResource(KUNMR.strings.vpn_local_network_permission_granted)
            else -> stringResource(KUNMR.strings.vpn_local_network_permission_not_granted)
        }
        val localNetworkDenied = localNetworkPermissionState.enforced && !localNetworkPermissionState.granted
        // Honest mitigation status: unsupported/failed attempts are surfaced instead of claiming
        // the default-ON switch always takes effect.
        val webrtcMitigationStatusText = when (webrtcMitigationState) {
            VpnWebRtcMitigationState.NOT_REPORTED ->
                stringResource(KUNMR.strings.vpn_webview_webrtc_mitigation_status_not_reported)
            VpnWebRtcMitigationState.APPLIED ->
                stringResource(KUNMR.strings.vpn_webview_webrtc_mitigation_status_applied)
            VpnWebRtcMitigationState.UNSUPPORTED ->
                stringResource(KUNMR.strings.vpn_webview_webrtc_mitigation_status_unsupported)
            VpnWebRtcMitigationState.FAILED ->
                stringResource(KUNMR.strings.vpn_webview_webrtc_mitigation_status_failed)
        }
        val appDetailsIntent = remember(context) {
            Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS).apply {
                data = Uri.fromParts("package", context.packageName, null)
            }
        }

        // --- Dialogs ------------------------------------------------------------------------

        if (showPasteDialog) {
            AlertDialog(
                onDismissRequest = {
                    showPasteDialog = false
                    pasteText = ""
                },
                title = { Text(text = stringResource(KUNMR.strings.vpn_import_paste_title)) },
                text = {
                    OutlinedTextField(
                        value = pasteText,
                        onValueChange = { pasteText = it },
                        label = { Text(text = stringResource(KUNMR.strings.vpn_import_paste)) },
                    )
                },
                confirmButton = {
                    TextButton(
                        onClick = {
                            val text = pasteText
                            showPasteDialog = false
                            pasteText = ""
                            if (text.isNotBlank()) {
                                importPaste(text)
                            }
                        },
                    ) {
                        Text(text = stringResource(MR.strings.action_ok))
                    }
                },
                dismissButton = {
                    TextButton(
                        onClick = {
                            showPasteDialog = false
                            pasteText = ""
                        },
                    ) {
                        Text(text = stringResource(MR.strings.action_cancel))
                    }
                },
            )
        }

        val actionProfile = profiles.firstOrNull { it.id == profileActionsFor }
        if (actionProfile != null) {
            AlertDialog(
                onDismissRequest = { profileActionsFor = null },
                title = { Text(text = stringResource(KUNMR.strings.vpn_profile_actions_title, actionProfile.name)) },
                text = {
                    Column {
                        if (activeProfileId == actionProfile.id) {
                            TextButton(
                                onClick = {
                                    profileActionsFor = null
                                    scope.launch {
                                        try {
                                            controller.selectActiveProfile(null)
                                        } catch (e: VpnException) {
                                            statusMessage = failureMessage(e.failure)
                                        } catch (e: Exception) {
                                            statusMessage = failureMessage(null)
                                        }
                                        profilesRefresh++
                                    }
                                },
                            ) {
                                Text(text = stringResource(KUNMR.strings.vpn_profile_clear_active))
                            }
                        } else {
                            TextButton(
                                onClick = {
                                    profileActionsFor = null
                                    scope.launch {
                                        try {
                                            controller.selectActiveProfile(actionProfile.id)
                                        } catch (e: VpnException) {
                                            statusMessage = failureMessage(e.failure)
                                        } catch (e: Exception) {
                                            statusMessage = failureMessage(null)
                                        }
                                        profilesRefresh++
                                    }
                                },
                            ) {
                                Text(text = stringResource(KUNMR.strings.vpn_profile_set_active))
                            }
                        }
                        TextButton(
                            onClick = {
                                profileActionsFor = null
                                renameTarget = actionProfile
                                renameText = actionProfile.name
                                renameInvalid = false
                            },
                        ) {
                            Text(text = stringResource(KUNMR.strings.vpn_profile_rename))
                        }
                        TextButton(
                            onClick = {
                                profileActionsFor = null
                                deleteTarget = actionProfile
                            },
                        ) {
                            Text(text = stringResource(KUNMR.strings.vpn_profile_delete))
                        }
                    }
                },
                confirmButton = {
                    TextButton(onClick = { profileActionsFor = null }) {
                        Text(text = stringResource(MR.strings.action_cancel))
                    }
                },
            )
        }

        val renameProfile = renameTarget
        if (renameProfile != null) {
            AlertDialog(
                onDismissRequest = { renameTarget = null },
                title = { Text(text = stringResource(KUNMR.strings.vpn_profile_rename)) },
                text = {
                    Column {
                        OutlinedTextField(
                            value = renameText,
                            onValueChange = {
                                renameText = it
                                renameInvalid = false
                            },
                            label = { Text(text = stringResource(KUNMR.strings.vpn_profile_name_label)) },
                            singleLine = true,
                        )
                        if (renameInvalid) {
                            Text(
                                text = stringResource(
                                    KUNMR.strings.vpn_profile_name_invalid,
                                    VpnPreferences.PROFILE_NAME_MAX_LENGTH,
                                ),
                            )
                        }
                    }
                },
                confirmButton = {
                    TextButton(
                        onClick = {
                            val clean = renameText.trim()
                            if (clean.isBlank() || clean.length > VpnPreferences.PROFILE_NAME_MAX_LENGTH) {
                                renameInvalid = true
                            } else {
                                try {
                                    controller.renameProfile(renameProfile.id, clean)
                                    renameTarget = null
                                } catch (e: VpnException) {
                                    statusMessage = failureMessage(e.failure)
                                } catch (e: Exception) {
                                    statusMessage = failureMessage(null)
                                }
                                profilesRefresh++
                            }
                        },
                    ) {
                        Text(text = stringResource(MR.strings.action_save))
                    }
                },
                dismissButton = {
                    TextButton(onClick = { renameTarget = null }) {
                        Text(text = stringResource(MR.strings.action_cancel))
                    }
                },
            )
        }

        val deleteProfile = deleteTarget
        if (deleteProfile != null) {
            AlertDialog(
                onDismissRequest = { deleteTarget = null },
                title = { Text(text = stringResource(KUNMR.strings.vpn_profile_delete)) },
                text = {
                    Text(text = stringResource(KUNMR.strings.vpn_profile_delete_confirm, deleteProfile.name))
                },
                confirmButton = {
                    TextButton(
                        onClick = {
                            deleteTarget = null
                            scope.launch {
                                try {
                                    controller.deleteProfile(deleteProfile.id)
                                } catch (e: VpnException) {
                                    statusMessage = failureMessage(e.failure)
                                } catch (e: Exception) {
                                    statusMessage = failureMessage(null)
                                }
                                profilesRefresh++
                            }
                        },
                    ) {
                        Text(text = stringResource(MR.strings.action_delete))
                    }
                },
                dismissButton = {
                    TextButton(onClick = { deleteTarget = null }) {
                        Text(text = stringResource(MR.strings.action_cancel))
                    }
                },
            )
        }

        if (showDnsDialog) {
            AlertDialog(
                onDismissRequest = { showDnsDialog = false },
                title = { Text(text = stringResource(KUNMR.strings.vpn_dns_override)) },
                text = {
                    Column {
                        OutlinedTextField(
                            value = dnsText,
                            onValueChange = {
                                dnsText = it
                                dnsInvalid = false
                            },
                            label = { Text(text = stringResource(KUNMR.strings.vpn_dns_override)) },
                            singleLine = true,
                        )
                        if (dnsInvalid) {
                            Text(text = stringResource(KUNMR.strings.vpn_dns_invalid))
                        }
                    }
                },
                confirmButton = {
                    TextButton(
                        onClick = {
                            if (ConfigProcessor.validateDnsOverride(dnsText) == null) {
                                val value = dnsText.trim()
                                showDnsDialog = false
                                scope.launch {
                                    try {
                                        controller.setDnsOverride(value)
                                    } catch (e: VpnException) {
                                        statusMessage = failureMessage(e.failure)
                                    } catch (e: Exception) {
                                        statusMessage = failureMessage(null)
                                    }
                                }
                            } else {
                                dnsInvalid = true
                            }
                        },
                    ) {
                        Text(text = stringResource(MR.strings.action_save))
                    }
                },
                dismissButton = {
                    TextButton(onClick = { showDnsDialog = false }) {
                        Text(text = stringResource(MR.strings.action_cancel))
                    }
                },
            )
        }

        if (showMtuDialog) {
            AlertDialog(
                onDismissRequest = { showMtuDialog = false },
                title = { Text(text = stringResource(KUNMR.strings.vpn_mtu_override)) },
                text = {
                    Column {
                        OutlinedTextField(
                            value = mtuText,
                            onValueChange = {
                                mtuText = it
                                mtuInvalid = false
                            },
                            label = { Text(text = stringResource(KUNMR.strings.vpn_mtu_override)) },
                            singleLine = true,
                        )
                        if (mtuInvalid) {
                            Text(
                                text = stringResource(
                                    KUNMR.strings.vpn_mtu_invalid,
                                    VpnPreferences.MTU_OVERRIDE_MIN,
                                    VpnPreferences.MTU_OVERRIDE_MAX,
                                ),
                            )
                        }
                    }
                },
                confirmButton = {
                    TextButton(
                        onClick = {
                            val value = mtuText.trim().toIntOrNull()
                            if (value != null && ConfigProcessor.validateMtuOverride(value) == null) {
                                showMtuDialog = false
                                scope.launch {
                                    try {
                                        controller.setMtuOverride(value)
                                    } catch (e: VpnException) {
                                        statusMessage = failureMessage(e.failure)
                                    } catch (e: Exception) {
                                        statusMessage = failureMessage(null)
                                    }
                                }
                            } else {
                                mtuInvalid = true
                            }
                        },
                    ) {
                        Text(text = stringResource(MR.strings.action_save))
                    }
                },
                dismissButton = {
                    TextButton(onClick = { showMtuDialog = false }) {
                        Text(text = stringResource(MR.strings.action_cancel))
                    }
                },
            )
        }

        // --- Items --------------------------------------------------------------------------

        return listOfNotNull(
            // Master switch: call the controller (persist + release/refresh) and refuse to arm
            // without an active profile so the app can never silently fail closed for all traffic.
            Preference.PreferenceItem.SwitchPreference(
                preference = preferences.enabled,
                title = stringResource(KUNMR.strings.vpn_enabled),
                subtitle = stringResource(KUNMR.strings.vpn_enabled_summary),
                onValueChanged = { newValue ->
                    when {
                        enablingBusy -> false
                        newValue && controller.activeProfileId().isBlank() -> {
                            statusMessage = VpnMessage(KUNMR.strings.vpn_master_requires_profile)
                            false
                        }
                        else -> {
                            enablingBusy = true
                            try {
                                controller.setEnabled(newValue)
                                statusMessage = null
                            } catch (e: VpnException) {
                                statusMessage = failureMessage(e.failure)
                            } catch (e: Exception) {
                                statusMessage = failureMessage(null)
                            } finally {
                                enablingBusy = false
                            }
                            false
                        }
                    }
                },
            ),

            // Tunnel status + connect/disconnect. Only meaningful while the feature is on.
            Preference.PreferenceItem.TextPreference(
                title = stringResource(KUNMR.strings.vpn_status_title),
                subtitle = statusSubtitle,
                visible = featureEnabled,
            ),
            statusMessage?.let { message ->
                Preference.PreferenceItem.InfoPreference(
                    title = stringResource(message.resource, *message.args.toTypedArray()),
                )
            },
            Preference.PreferenceItem.TextPreference(
                title = stringResource(KUNMR.strings.vpn_connect),
                visible = featureEnabled,
                onClick = { if (canConnect) connectNow() },
            ),
            Preference.PreferenceItem.TextPreference(
                title = stringResource(KUNMR.strings.vpn_disconnect),
                visible = featureEnabled,
                onClick = { if (canDisconnect) disconnectNow() },
            ),

            // Android Local Network Protection (API 37+): app-wide and independent of the VPN
            // master switch, because targetSdk 37 gates ALL app LAN traffic (direct LAN source
            // URLs too). Always visible so a default-off feature still has an in-app grant path.
            Preference.PreferenceGroup(
                title = stringResource(KUNMR.strings.vpn_local_network_permission_title),
                preferenceItems = buildList {
                    add(
                        Preference.PreferenceItem.TextPreference(
                            title = localNetworkStatus,
                        ),
                    )
                    add(
                        Preference.PreferenceItem.InfoPreference(
                            title = stringResource(KUNMR.strings.vpn_local_network_permission_summary),
                        ),
                    )
                    if (localNetworkDenied) {
                        add(
                            Preference.PreferenceItem.TextPreference(
                                title = stringResource(KUNMR.strings.vpn_local_network_permission_grant),
                                onClick = { requestLocalNetworkPermission() },
                            ),
                        )
                        add(
                            Preference.PreferenceItem.TextPreference(
                                title = stringResource(KUNMR.strings.vpn_local_network_permission_open_settings),
                                onClick = { context.startActivityOrToast(appDetailsIntent) },
                            ),
                        )
                    }
                    add(
                        Preference.PreferenceItem.InfoPreference(
                            title = stringResource(KUNMR.strings.vpn_local_network_permission_background_hint),
                        ),
                    )
                },
            ),

            // Profiles: encrypted configs are imported, never auto-activated or auto-connected.
            Preference.PreferenceGroup(
                title = stringResource(KUNMR.strings.vpn_profiles_title),
                visible = featureEnabled,
                preferenceItems = buildList {
                    if (profiles.isEmpty()) {
                        add(
                            Preference.PreferenceItem.TextPreference(
                                title = stringResource(KUNMR.strings.vpn_profiles_none),
                            ),
                        )
                    } else {
                        profiles.forEach { profile ->
                            val subtitleParts = buildList {
                                if (activeProfileId.isNotEmpty() && profile.id == activeProfileId) {
                                    add(stringResource(KUNMR.strings.vpn_profile_active))
                                }
                                if (unreadableProfileIds.contains(profile.id)) {
                                    add(stringResource(KUNMR.strings.vpn_profile_undecryptable))
                                }
                                profile.warnings.forEach { warning ->
                                    vpnWarningText(warning)?.let { add(it) }
                                }
                            }
                            add(
                                Preference.PreferenceItem.TextPreference(
                                    title = profile.name,
                                    subtitle = subtitleParts.joinToString("\n").ifBlank { null },
                                    onClick = { profileActionsFor = profile.id },
                                ),
                            )
                        }
                    }
                    add(
                        Preference.PreferenceItem.TextPreference(
                            title = stringResource(KUNMR.strings.vpn_import_from_file),
                            subtitle = stringResource(KUNMR.strings.vpn_import_summary),
                            onClick = { fileLauncher.launch(arrayOf("*/*")) },
                        ),
                    )
                    add(
                        Preference.PreferenceItem.TextPreference(
                            title = stringResource(KUNMR.strings.vpn_import_paste),
                            onClick = { showPasteDialog = true },
                        ),
                    )
                    add(
                        Preference.PreferenceItem.InfoPreference(
                            title = stringResource(KUNMR.strings.vpn_import_hint),
                        ),
                    )
                },
            ),

            // Network: DNS/MTU precedence, system-VPN coexistence.
            Preference.PreferenceGroup(
                title = stringResource(KUNMR.strings.vpn_network_title),
                visible = featureEnabled,
                preferenceItems = buildList {
                    add(
                        Preference.PreferenceItem.TextPreference(
                            title = stringResource(KUNMR.strings.vpn_dns_override),
                            subtitle = stringResource(KUNMR.strings.vpn_dns_override_summary),
                            onClick = {
                                dnsText = preferences.dnsOverride.get()
                                dnsInvalid = false
                                showDnsDialog = true
                            },
                        ),
                    )
                    add(
                        Preference.PreferenceItem.InfoPreference(
                            title = stringResource(KUNMR.strings.vpn_network_info),
                        ),
                    )
                    add(
                        Preference.PreferenceItem.TextPreference(
                            title = stringResource(KUNMR.strings.vpn_mtu_override),
                            subtitle = stringResource(
                                KUNMR.strings.vpn_mtu_override_summary,
                                VpnPreferences.MTU_OVERRIDE_MIN,
                                VpnPreferences.MTU_OVERRIDE_MAX,
                            ),
                            onClick = {
                                mtuText = preferences.mtuOverride().toString()
                                mtuInvalid = false
                                showMtuDialog = true
                            },
                        ),
                    )
                    if (systemVpnActive) {
                        add(
                            Preference.PreferenceItem.InfoPreference(
                                title = stringResource(KUNMR.strings.vpn_system_vpn_active_warning),
                            ),
                        )
                    }
                    add(
                        Preference.PreferenceItem.CustomPreference(
                            title = stringResource(KUNMR.strings.vpn_system_vpn_pause),
                            content = {
                                SwitchPreferenceWidget(
                                    title = stringResource(KUNMR.strings.vpn_system_vpn_pause),
                                    subtitle = stringResource(KUNMR.strings.vpn_system_vpn_pause_summary),
                                    checked = systemVpnBlock,
                                    onCheckedChanged = { checked ->
                                        scope.launch {
                                            try {
                                                controller.setSystemVpnPolicy(
                                                    if (checked) {
                                                        SystemVpnPolicy.BLOCK_WHEN_VPN_ACTIVE
                                                    } else {
                                                        SystemVpnPolicy.ALLOW_WITH_WARNING
                                                    },
                                                )
                                                systemVpnBlock = checked
                                            } catch (e: VpnException) {
                                                statusMessage = failureMessage(e.failure)
                                            } catch (e: Exception) {
                                                statusMessage = failureMessage(null)
                                            }
                                        }
                                    },
                                )
                            },
                        ),
                    )
                },
            ),

            // Per-target routing: only the configurable targets get toggles; Google Drive is
            // shown disabled as direct-only/unavailable because its raw transport cannot use the
            // local proxy (Drive sync is not routed through the tunnel).
            Preference.PreferenceGroup(
                title = stringResource(KUNMR.strings.vpn_targets_title),
                visible = featureEnabled,
                preferenceItems = buildList {
                    add(
                        Preference.PreferenceItem.InfoPreference(
                            title = stringResource(KUNMR.strings.vpn_targets_info),
                        ),
                    )
                    targetOrder.forEach { target ->
                        val (title, subtitle) = targetTitles.getValue(target)
                        add(
                            Preference.PreferenceItem.CustomPreference(
                                title = title,
                                content = {
                                    SwitchPreferenceWidget(
                                        title = title,
                                        subtitle = subtitle,
                                        checked = targetToggles[target] == true,
                                        onCheckedChanged = { checked ->
                                            scope.launch {
                                                try {
                                                    controller.setTargetTunnelEnabled(target, checked)
                                                    targetToggles = targetToggles + (target to checked)
                                                } catch (e: VpnException) {
                                                    statusMessage = failureMessage(e.failure)
                                                } catch (e: Exception) {
                                                    statusMessage = failureMessage(null)
                                                }
                                            }
                                        },
                                    )
                                },
                            ),
                        )
                    }
                    add(
                        Preference.PreferenceItem.CustomPreference(
                            title = stringResource(KUNMR.strings.vpn_target_google_drive),
                            content = {
                                TextPreferenceWidget(
                                    title = stringResource(KUNMR.strings.vpn_target_google_drive),
                                    subtitle = stringResource(KUNMR.strings.vpn_target_google_drive_summary),
                                    enabled = false,
                                    onPreferenceClick = null,
                                )
                            },
                        ),
                    )
                },
            ),

            // Behaviour: WebView routing, on-demand and idle/hold timers.
            Preference.PreferenceGroup(
                title = stringResource(KUNMR.strings.vpn_behavior_title),
                visible = featureEnabled,
                preferenceItems = buildList {
                    add(
                        Preference.PreferenceItem.CustomPreference(
                            title = stringResource(KUNMR.strings.vpn_webview_tunneling),
                            content = {
                                SwitchPreferenceWidget(
                                    title = stringResource(KUNMR.strings.vpn_webview_tunneling),
                                    subtitle = stringResource(KUNMR.strings.vpn_webview_tunneling_summary),
                                    checked = webViewTunneling,
                                    onCheckedChanged = { checked ->
                                        scope.launch {
                                            try {
                                                controller.setWebViewTunneling(checked)
                                                webViewTunneling = checked
                                            } catch (e: VpnException) {
                                                statusMessage = failureMessage(e.failure)
                                            } catch (e: Exception) {
                                                statusMessage = failureMessage(null)
                                            }
                                        }
                                    },
                                )
                            },
                        ),
                    )
                    add(
                        Preference.PreferenceItem.InfoPreference(
                            title = stringResource(KUNMR.strings.vpn_webview_caveats),
                        ),
                    )
                    add(
                        Preference.PreferenceItem.SwitchPreference(
                            preference = preferences.onDemand,
                            title = stringResource(KUNMR.strings.vpn_on_demand),
                            subtitle = stringResource(KUNMR.strings.vpn_on_demand_summary),
                            onValueChanged = { newValue ->
                                controller.setOnDemand(newValue)
                                false
                            },
                        ),
                    )
                    add(
                        Preference.PreferenceItem.BasicListPreference(
                            value = idleTimeout.toString(),
                            entries = idleEntries,
                            title = stringResource(KUNMR.strings.vpn_idle_timeout),
                            subtitleProvider = { _, entries -> entries[idleTimeout.toString()] },
                            onValueChanged = { selected ->
                                controller.setIdleTimeoutSeconds(
                                    selected.toInt().coerceIn(
                                        VpnPreferences.IDLE_TIMEOUT_MIN,
                                        VpnPreferences.IDLE_TIMEOUT_MAX,
                                    ),
                                )
                            },
                        ),
                    )
                    add(
                        Preference.PreferenceItem.BasicListPreference(
                            value = minHold.toString(),
                            entries = minHoldEntries,
                            title = stringResource(KUNMR.strings.vpn_min_hold),
                            subtitleProvider = { _, entries -> entries[minHold.toString()] },
                            onValueChanged = { selected ->
                                controller.setMinHoldSeconds(
                                    selected.toInt().coerceIn(
                                        VpnPreferences.MIN_HOLD_MIN,
                                        VpnPreferences.MIN_HOLD_MAX,
                                    ),
                                )
                            },
                        ),
                    )
                },
            ),

            // Compatibility: advanced WebRTC/WebTransport mitigation toggle for tunneled WebViews
            // plus its recorded capability/registration status (best-effort, not a guarantee).
            Preference.PreferenceGroup(
                title = stringResource(KUNMR.strings.vpn_compatibility_title),
                visible = featureEnabled,
                preferenceItems = listOf(
                    Preference.PreferenceItem.CustomPreference(
                        title = stringResource(KUNMR.strings.vpn_webview_webrtc_mitigation),
                        content = {
                            SwitchPreferenceWidget(
                                title = stringResource(KUNMR.strings.vpn_webview_webrtc_mitigation),
                                subtitle = stringResource(
                                    KUNMR.strings.vpn_webview_webrtc_mitigation_summary,
                                ),
                                checked = webRtcMitigation,
                                onCheckedChanged = { checked ->
                                    scope.launch {
                                        try {
                                            controller.setWebRtcMitigation(checked)
                                            webRtcMitigation = checked
                                        } catch (e: VpnException) {
                                            statusMessage = failureMessage(e.failure)
                                        } catch (e: Exception) {
                                            statusMessage = failureMessage(null)
                                        }
                                    }
                                },
                            )
                        },
                    ),
                    Preference.PreferenceItem.InfoPreference(
                        title = webrtcMitigationStatusText,
                    ),
                ),
            ),

            // What this feature is and is not (local userspace proxy, not an OS VPN).
            Preference.PreferenceGroup(
                title = stringResource(KUNMR.strings.vpn_limitations_title),
                visible = featureEnabled,
                preferenceItems = listOf(
                    Preference.PreferenceItem.InfoPreference(
                        title = stringResource(KUNMR.strings.vpn_limitation_scope),
                    ),
                    Preference.PreferenceItem.InfoPreference(
                        title = stringResource(KUNMR.strings.vpn_limitation_single_profile),
                    ),
                    Preference.PreferenceItem.InfoPreference(
                        title = stringResource(KUNMR.strings.vpn_limitation_local_proxy),
                    ),
                    // KUN -->
                    Preference.PreferenceItem.InfoPreference(
                        title = stringResource(KUNMR.strings.vpn_limitation_extension_clients),
                    ),
                    // KUN <--
                    Preference.PreferenceItem.InfoPreference(
                        title = stringResource(KUNMR.strings.vpn_limitation_dns),
                    ),
                    Preference.PreferenceItem.InfoPreference(
                        title = stringResource(KUNMR.strings.vpn_limitation_ignored),
                    ),
                    Preference.PreferenceItem.InfoPreference(
                        title = stringResource(KUNMR.strings.vpn_limitation_notification),
                    ),
                ),
            ),
        )
    }
}
