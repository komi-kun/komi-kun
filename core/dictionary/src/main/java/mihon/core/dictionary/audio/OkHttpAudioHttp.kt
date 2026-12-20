// SPDX-License-Identifier: GPL-3.0-or-later
// KUN -->
// Default [AudioHttp] implementation over the app's OkHttp stack (core:common exposes OkHttp as
// `api`). GET-only; the audio handlers never POST.
package mihon.core.dictionary.audio

import komikun.network.KunRouteScope
import komikun.network.KunRouteTarget
import komikun.network.KunScopedClientCache
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import okhttp3.FormBody
import okhttp3.OkHttpClient
import okhttp3.Request
import java.util.concurrent.TimeUnit

class OkHttpAudioHttp(
    // KUN -->
    // Resolve the client per request so a route/target change is picked up by long-lived
    // instances (WordAudioBridge / settings screens) without rebuilding them.
    private val clientProvider: () -> OkHttpClient = { sharedClient },
) : AudioHttp {

    constructor(client: OkHttpClient) : this({ client })

    private val client: OkHttpClient
        get() = clientProvider()
    // KUN <--

    override suspend fun get(url: String): AudioHttpResponse = withContext(Dispatchers.IO) {
        try {
            val request = Request.Builder().url(url).get().build()
            client.newCall(request).execute().use { response ->
                AudioHttpResponse(
                    ok = response.isSuccessful,
                    status = response.code,
                    bodyText = response.body.string(),
                )
            }
        } catch (_: Exception) {
            AudioHttpResponse(ok = false, status = 0, bodyText = "")
        }
    }

    override suspend fun postForm(url: String, formFields: Map<String, String>): AudioHttpResponse = withContext(Dispatchers.IO) {
        try {
            val body = FormBody.Builder().apply {
                formFields.forEach { (k, v) -> add(k, v) }
            }.build()
            val request = Request.Builder().url(url).post(body).build()
            client.newCall(request).execute().use { response ->
                AudioHttpResponse(
                    ok = response.isSuccessful,
                    status = response.code,
                    bodyText = response.body.string(),
                )
            }
        } catch (_: Exception) {
            AudioHttpResponse(ok = false, status = 0, bodyText = "")
        }
    }

    companion object {
        // KUN -->
        // Dictionary audio is a named VPN route target: generation-aware, default direct; with its
        // tunnel toggle on it uses the authenticated loopback proxy and fails closed when unavailable.
        private val sharedClientCache = KunScopedClientCache(
            KunRouteScope.Target(KunRouteTarget.DICTIONARY_AUDIO),
        ) {
            OkHttpClient.Builder()
                .connectTimeout(5, TimeUnit.SECONDS)
                .readTimeout(10, TimeUnit.SECONDS)
                .callTimeout(15, TimeUnit.SECONDS)
                .followRedirects(true)
                .followSslRedirects(true)
        }

        val sharedClient: OkHttpClient
            get() = sharedClientCache.get()
        // KUN <--

        private fun defaultClient(): OkHttpClient = sharedClient
    }
}
// KUN <--
