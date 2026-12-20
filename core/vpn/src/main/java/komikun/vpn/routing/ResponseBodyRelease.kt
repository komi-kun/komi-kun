// SPDX-License-Identifier: Apache-2.0
package komikun.vpn.routing

import okhttp3.MediaType
import okhttp3.ResponseBody
import okio.Buffer
import okio.BufferedSource
import okio.ForwardingSource
import okio.buffer
import java.util.concurrent.atomic.AtomicBoolean

/**
 * Wraps [body] so [onDone] runs exactly once when the body reaches EOF, errors, or is closed.
 *
 * Shared by both routing interceptors ([KunTunnelLeaseInterceptor] releases its lease/tracked
 * handle, [KunDirectRouteGuardInterceptor] releases its direct-call handle). OkHttp funnels every
 * consumption path through [source], so wrapping the source captures explicit close, full read
 * and error without overriding final methods.
 */
internal fun wrapResponseBodyOnce(
    body: ResponseBody,
    onDone: () -> Unit,
): ResponseBody = OnceDoneResponseBody(body, onDone)

private class OnceDoneResponseBody(
    private val delegate: ResponseBody,
    private val onDone: () -> Unit,
) : ResponseBody() {

    private val released = AtomicBoolean(false)

    override fun contentType(): MediaType? = delegate.contentType()

    override fun contentLength(): Long = delegate.contentLength()

    override fun source(): BufferedSource {
        val source = delegate.source()
        return object : ForwardingSource(source) {
            override fun read(
                sink: Buffer,
                byteCount: Long,
            ): Long {
                return try {
                    val read = super.read(sink, byteCount)
                    if (read == -1L) release()
                    read
                } catch (t: Throwable) {
                    release()
                    throw t
                }
            }

            override fun close() {
                try {
                    super.close()
                } finally {
                    release()
                }
            }
        }.buffer()
    }

    private fun release() {
        if (released.compareAndSet(false, true)) {
            runCatching { onDone() }
        }
    }
}
