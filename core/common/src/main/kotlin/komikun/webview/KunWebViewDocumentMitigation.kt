// SPDX-License-Identifier: Apache-2.0
// In-app VPN WebView mitigation (Option C follow-up): shadow the WebRTC/WebTransport entry points
// at document start for tunnel-required WebViews only. It is a GPL-free core-common hook shared
// by the app WebView screens and the hidden Cloudflare WebView interceptor; it has no secrets and
// logs nothing. This is a mitigation, not a guarantee: ordinary WebRTC/WebTransport could use
// direct UDP/TCP when the script is unavailable (unsupported WebView feature or worker scripts),
// and normal page JavaScript must keep working.
package komikun.webview

import android.webkit.WebView
import androidx.webkit.WebViewCompat
import androidx.webkit.WebViewFeature
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow

/**
 * Document-start script that shadows the WebRTC/WebTransport constructors on `globalThis` as
 * `undefined`, non-writable and non-configurable. Each target is handled independently with a
 * `try`/`catch` `delete` fallback; normal media APIs and networking (`fetch`/XHR/WebSocket/
 * ServiceWorker/cookies) are untouched.
 */
val KUN_VPN_WEBRTC_MITIGATION_JS: String = """
(function () {
    var names = ["RTCPeerConnection", "webkitRTCPeerConnection", "RTCDataChannel", "WebTransport"];
    var root = typeof globalThis !== "undefined" ? globalThis : this;
    for (var i = 0; i < names.length; i++) {
        var name = names[i];
        try {
            Object.defineProperty(root, name, {
                value: undefined,
                writable: false,
                enumerable: false,
                configurable: false
            });
        } catch (defineError) {
            try {
                delete root[name];
            } catch (deleteError) {
                // Best effort only: some engines cannot redefine or delete the binding.
            }
        }
    }
})();
""".trimIndent()

/** Recorded outcome of the last tunnel-required WebView mitigation attempt. */
enum class VpnWebRtcMitigationState {
    /** No tunnel-required WebView has attempted the mitigation yet. */
    NOT_REPORTED,

    /** The script was registered on the last tunnel-required WebView. */
    APPLIED,

    /** The WebView does not support document-start scripts; the page loaded without it. */
    UNSUPPORTED,

    /** Registration threw; the page loaded without the mitigation. */
    FAILED,
}

/**
 * Records the capability/registration outcome of the WebRTC/WebTransport mitigation so the
 * settings UI can state honestly whether it is actually in effect. Pure and injectable so the
 * classification can be unit-tested without Android.
 */
class VpnWebRtcMitigationTracker(
    private val isSupported: () -> Boolean,
) {
    private val _state = MutableStateFlow(VpnWebRtcMitigationState.NOT_REPORTED)
    val state: StateFlow<VpnWebRtcMitigationState> = _state.asStateFlow()

    /**
     * Applies the mitigation when [tunnelRequired]; direct-route WebViews (`false`) are left
     * untouched and keep the recorded state. Never throws; the recorded state reflects the
     * outcome ([VpnWebRtcMitigationState.UNSUPPORTED] / [VpnWebRtcMitigationState.FAILED]).
     */
    fun apply(tunnelRequired: Boolean, register: () -> Unit): Boolean {
        if (!tunnelRequired) return false
        val supported = try {
            isSupported()
        } catch (_: Throwable) {
            false
        }
        if (!supported) {
            _state.value = VpnWebRtcMitigationState.UNSUPPORTED
            return false
        }
        return try {
            register()
            _state.value = VpnWebRtcMitigationState.APPLIED
            true
        } catch (_: Throwable) {
            _state.value = VpnWebRtcMitigationState.FAILED
            false
        }
    }

    internal fun reset() {
        _state.value = VpnWebRtcMitigationState.NOT_REPORTED
    }
}

/**
 * Process-wide mitigation capability/status source. The helper records every tunnel-required
 * attempt here (no extra call-site changes needed), and `SettingsVpnScreen` observes [state] to
 * show the honest status (applied / unsupported / failed / not reported yet).
 */
object VpnWebRtcMitigationStatus {
    private val tracker = VpnWebRtcMitigationTracker {
        try {
            WebViewFeature.isFeatureSupported(WebViewFeature.DOCUMENT_START_SCRIPT)
        } catch (_: Throwable) {
            false
        }
    }

    val state: StateFlow<VpnWebRtcMitigationState> = tracker.state

    internal fun apply(tunnelRequired: Boolean, register: () -> Unit): Boolean =
        tracker.apply(tunnelRequired, register)

    internal fun resetForTest() = tracker.reset()
}

/**
 * Installs [KUN_VPN_WEBRTC_MITIGATION_JS] as a document-start script on this WebView for every
 * origin (`setOf("*")`, which WebKit applies to the main frame and its iframes).
 *
 * Call this before the first `loadUrl` on a tunnel-required WebView (a `KunWebViewSession` with
 * `usesProxy == true`, or a hidden Cloudflare WebView whose acquired session uses the proxy).
 * Direct-route WebViews pass `tunnelRequired = false` and are left untouched.
 *
 * Returns `true` only when the script was registered. When
 * `WebViewFeature.DOCUMENT_START_SCRIPT` is unsupported or registration fails, this returns
 * `false`, records [VpnWebRtcMitigationState.UNSUPPORTED]/[VpnWebRtcMitigationState.FAILED] for
 * the settings status, and the page still loads without the mitigation (documented limitation:
 * the WebView can then use direct WebRTC/WebTransport UDP/TCP). It never throws.
 */
fun WebView.applyVpnWebRtcMitigation(tunnelRequired: Boolean): Boolean =
    VpnWebRtcMitigationStatus.apply(tunnelRequired) {
        WebViewCompat.addDocumentStartJavaScript(this, KUN_VPN_WEBRTC_MITIGATION_JS, setOf("*"))
    }
