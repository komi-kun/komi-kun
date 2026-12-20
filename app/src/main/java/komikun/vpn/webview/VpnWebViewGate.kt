// SPDX-License-Identifier: Apache-2.0
package komikun.vpn.webview

import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.Stable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import eu.kanade.presentation.components.AppBar
import komikun.network.KunNetworkRouting
import komikun.network.KunRouteAction
import komikun.network.KunRouteException
import komikun.network.KunWebViewSession
import komikun.vpn.model.VpnFailure
import komikun.vpn.ui.vpnFailureResource
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.isActive
import kotlinx.coroutines.withContext
import mihon.app.di.appGraph
import mihon.icons.materialsymbols.MaterialSymbols
import mihon.icons.materialsymbols.rounded.Close
import tachiyomi.i18n.MR
import tachiyomi.i18n.kun.KUNMR
import tachiyomi.presentation.core.components.material.Scaffold
import tachiyomi.presentation.core.i18n.stringResource
import tachiyomi.presentation.core.util.collectAsState

/**
 * The WebView side of the in-app VPN (Option C): stock WebView + androidx `PROXY_OVERRIDE`
 * pointed at the app-owned loopback HTTP relay (which injects the tunnel's HTTP proxy
 * credentials), managed by the feature's process-wide session manager through the GPL-free seam
 * [KunNetworkRouting.acquireWebViewSession].
 *
 * Screens must not construct or load a WebView while no valid session is held: the gate acquires
 * the session on IO before returning an allowed state, closes it on dispose/transition, and
 * renders [isLoading] / [failureCode] so the screen can unmount the WebView and show the blocked
 * UI (fail closed). While allowed, the screen must also check `session.isValid` in
 * `shouldOverrideUrlLoading` (see the WebView call sites) so a session that retires between
 * recompositions can never load.
 */
private sealed interface VpnWebViewGateState {
    data object Loading : VpnWebViewGateState

    data class Allowed(val session: KunWebViewSession) : VpnWebViewGateState

    data class Blocked(val failureCode: String?) : VpnWebViewGateState
}

/**
 * Result of [rememberVpnWebViewGate]: [session] is non-null only while a valid WebView session
 * is held; [failureCode] is a stable [VpnFailure] name (or null for the generic blocked text);
 * [retry] re-acquires after the route/user changed.
 */
@Stable
class VpnWebViewGate internal constructor(
    val session: KunWebViewSession?,
    val isLoading: Boolean,
    val failureCode: String?,
    private val onRetry: () -> Unit,
) {
    fun retry() = onRetry()
}

/**
 * Acquires and watches a `KunWebViewSession` for [sourceId] (`null` = app-wide WebView, such as
 * the login WebViews). The session is acquired off the main thread, held while allowed, closed
 * when it becomes invalid (tunnel retired / route changed / port rotated) or the composable
 * leaves composition, and re-acquired when the routing policy itself changed. A tunnel drop
 * without a policy change transitions to Blocked; the blocked UI's retry button re-acquires.
 */
@Composable
fun rememberVpnWebViewGate(sourceId: Long?): VpnWebViewGate {
    val context = LocalContext.current
    val controller = remember(context) { context.appGraph.vpnController }

    // Collected so any controller/state change recomposes and the validity check below runs.
    val tunnelState by controller.state.collectAsStateWithLifecycle()
    val routeGeneration by controller.routeGeneration.collectAsStateWithLifecycle()
    val sourceRouteGeneration by controller.sourceRouteGeneration.collectAsStateWithLifecycle()
    val proxyEndpoint by controller.proxyEndpoint.collectAsStateWithLifecycle()
    val featureEnabled by controller.preferences.enabled.collectAsState()
    val activeProfileId by controller.preferences.activeProfileId.collectAsState()

    val sessionState = remember(sourceId) { mutableStateOf<KunWebViewSession?>(null) }
    val gateState = remember(sourceId) { mutableStateOf<VpnWebViewGateState>(VpnWebViewGateState.Loading) }
    var retryToken by remember(sourceId) { mutableIntStateOf(0) }
    var acquiredPolicyKey by remember(sourceId) { mutableStateOf<Pair<Long, Long>?>(null) }

    val policyKey = routeGeneration to sourceRouteGeneration
    val latestPolicyKey = rememberUpdatedState(policyKey)

    // Acquire only on enter/retry/source change: do NOT key on tunnel phase/generation, because
    // acquiring may itself start the tunnel and change those (cancelling an in-flight acquire
    // could leave the process-wide proxy override uncertain).
    LaunchedEffect(sourceId, retryToken) {
        sessionState.value?.close()
        sessionState.value = null
        gateState.value = VpnWebViewGateState.Loading
        var acquired: KunWebViewSession? = null
        try {
            withContext(Dispatchers.IO) {
                acquired = KunNetworkRouting.acquireWebViewSession(sourceId)
            }
            val session = acquired ?: return@LaunchedEffect
            if (!isActive) {
                session.close()
                return@LaunchedEffect
            }
            if (!session.isValid) {
                session.close()
                gateState.value = VpnWebViewGateState.Blocked(blockedFailureCode(sourceId))
            } else {
                sessionState.value = session
                gateState.value = VpnWebViewGateState.Allowed(session)
            }
            acquiredPolicyKey = latestPolicyKey.value
        } catch (e: CancellationException) {
            // Disposed/cancelled while `withContext` was dispatching back: the session may
            // already have been returned by the block, so close it rather than leak it.
            acquired?.close()
            throw e
        } catch (e: KunRouteException) {
            acquired?.close()
            gateState.value = VpnWebViewGateState.Blocked(e.code)
            acquiredPolicyKey = latestPolicyKey.value
        } catch (e: Exception) {
            acquired?.close()
            gateState.value = VpnWebViewGateState.Blocked(null)
            acquiredPolicyKey = latestPolicyKey.value
        }
    }

    // Validity watcher: a session is single-use. When the held session can no longer serve loads
    // (route no longer proxy/direct, tunnel retired, endpoint port rotated), close it immediately
    // and transition to Blocked — the screen unmounts the WebView. A policy change (master switch,
    // webViewTunneling, source mode, port rotation) re-acquires automatically; a tunnel drop does
    // not, so a failing tunnel never auto-restarts in a loop (Retry is explicit).
    LaunchedEffect(
        tunnelState,
        policyKey,
        proxyEndpoint,
        featureEnabled,
        activeProfileId,
        gateState.value,
    ) {
        val current = gateState.value as? VpnWebViewGateState.Allowed ?: return@LaunchedEffect
        if (!current.session.isValid) {
            current.session.close()
            sessionState.value = null
            val acquired = acquiredPolicyKey
            if (acquired != null && acquired != policyKey) {
                gateState.value = VpnWebViewGateState.Loading
                retryToken++
            } else {
                gateState.value = VpnWebViewGateState.Blocked(blockedFailureCode(sourceId))
            }
        } else {
            // The session survived this policy bump (e.g. an unrelated app-default/target change):
            // adopt the new key so a LATER invalidation from a tunnel drop is treated as a drop
            // (explicit Retry), not as an unhandled policy change that would auto-reacquire.
            acquiredPolicyKey = policyKey
        }
    }

    // Policy change while already blocked (e.g. the user turned the VPN off or changed source
    // mode): re-acquire once under the new route instead of leaving the page stuck.
    LaunchedEffect(policyKey) {
        val acquired = acquiredPolicyKey
        if (acquired != null && acquired != policyKey && gateState.value is VpnWebViewGateState.Blocked) {
            gateState.value = VpnWebViewGateState.Loading
            retryToken++
        }
    }

    DisposableEffect(sourceId) {
        onDispose {
            sessionState.value?.close()
            sessionState.value = null
        }
    }

    val effectiveState = when (val state = gateState.value) {
        is VpnWebViewGateState.Allowed ->
            if (state.session.isValid) {
                state
            } else {
                VpnWebViewGateState.Blocked(blockedFailureCode(sourceId))
            }
        else -> state
    }
    return VpnWebViewGate(
        session = (effectiveState as? VpnWebViewGateState.Allowed)?.session,
        isLoading = effectiveState is VpnWebViewGateState.Loading,
        failureCode = (effectiveState as? VpnWebViewGateState.Blocked)?.failureCode,
        onRetry = { retryToken++ },
    )
}

private fun blockedFailureCode(sourceId: Long?): String? {
    val route = KunNetworkRouting.webViewRoute(sourceId)
    return route.takeIf { it.action == KunRouteAction.FAIL }?.failureCode
}

/**
 * Resolves whether tunneled WebViews for [sourceId] (`null` = app-wide/global) should get the
 * WebRTC/WebTransport document-start mitigation: a source override wins when known, otherwise
 * the global setting. Callers still gate on `session.usesProxy`; this setting never changes
 * routing.
 */
@Composable
fun rememberVpnWebRtcMitigationEnabled(sourceId: Long?): Boolean {
    val context = LocalContext.current
    val controller = remember(context) { context.appGraph.vpnController }
    return controller.isWebRtcMitigationEnabled(sourceId)
}

/** Full blocked screen (AppBar + message + optional Retry) for screens that can only show it. */
@Composable
fun VpnWebViewBlockedScreen(
    onUp: () -> Unit,
    failureCode: String? = null,
    onRetry: (() -> Unit)? = null,
) {
    Scaffold(
        topBar = {
            AppBar(
                title = stringResource(KUNMR.strings.vpn_webview_blocked_title),
                navigateUp = onUp,
                navigationIcon = MaterialSymbols.Rounded.Close,
            )
        },
    ) { contentPadding ->
        VpnWebViewBlockedPane(
            failureCode = failureCode,
            onRetry = onRetry,
            modifier = Modifier
                .fillMaxSize()
                .padding(contentPadding),
        )
    }
}

/** Inline blocked pane for screens that keep their AppBar and swap only the WebView body. */
@Composable
fun VpnWebViewBlockedPane(
    failureCode: String? = null,
    onRetry: (() -> Unit)? = null,
    modifier: Modifier = Modifier,
) {
    val failure = failureCode?.let { code -> VpnFailure.entries.firstOrNull { it.name == code } }
    val message = if (failure != null) {
        stringResource(vpnFailureResource(failure))
    } else {
        stringResource(KUNMR.strings.vpn_webview_blocked_message)
    }
    Box(
        modifier = modifier.padding(16.dp),
        contentAlignment = Alignment.Center,
    ) {
        Column(horizontalAlignment = Alignment.CenterHorizontally) {
            Text(
                text = message,
                style = MaterialTheme.typography.bodyMedium,
            )
            if (onRetry != null) {
                TextButton(onClick = onRetry) {
                    Text(text = stringResource(MR.strings.action_retry))
                }
            }
        }
    }
}

/** Inline loading pane while the WebView session is being acquired. */
@Composable
fun VpnWebViewLoadingPane(modifier: Modifier = Modifier) {
    Box(
        modifier = modifier.fillMaxSize(),
        contentAlignment = Alignment.Center,
    ) {
        CircularProgressIndicator()
    }
}
