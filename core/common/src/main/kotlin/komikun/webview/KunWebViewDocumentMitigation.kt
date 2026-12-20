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
 * `false` and the page still loads without the mitigation (documented limitation: the WebView
 * can then use direct WebRTC/WebTransport UDP/TCP). It never throws.
 */
fun WebView.applyVpnWebRtcMitigation(tunnelRequired: Boolean): Boolean {
    if (!tunnelRequired) return false
    return try {
        if (!WebViewFeature.isFeatureSupported(WebViewFeature.DOCUMENT_START_SCRIPT)) {
            false
        } else {
            WebViewCompat.addDocumentStartJavaScript(this, KUN_VPN_WEBRTC_MITIGATION_JS, setOf("*"))
            true
        }
    } catch (_: Throwable) {
        false
    }
}
