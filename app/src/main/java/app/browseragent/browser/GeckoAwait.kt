package app.browseragent.browser

import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withTimeoutOrNull
import org.mozilla.geckoview.GeckoResult
import kotlin.coroutines.resume

/** How a GeckoResult settled while the caller waited for it. */
internal sealed interface GeckoSettled<out T> {
    /** The result resolved with [value]. */
    data class Value<T>(val value: T?) : GeckoSettled<T>

    /** The result failed with [error] (or the call itself threw). */
    data class Failed(val error: Throwable?) : GeckoSettled<Nothing>

    /** No answer arrived before the timeout, so the caller must not wait any longer. */
    data object Timeout : GeckoSettled<Nothing>
}

/**
 * Waits for a GeckoResult for at most [timeoutMs] without blocking the main thread.
 * Cancelling the caller cancels the wait; late GeckoResult callbacks are ignored.
 */
internal suspend fun <T> GeckoResult<T>.awaitSettled(timeoutMs: Long): GeckoSettled<T> =
    withTimeoutOrNull(timeoutMs) {
        suspendCancellableCoroutine { cont ->
            try {
                accept(
                    { value -> if (cont.isActive) cont.resume(GeckoSettled.Value(value)) },
                    { error -> if (cont.isActive) cont.resume(GeckoSettled.Failed(error)) },
                )
            } catch (e: Exception) {
                if (cont.isActive) cont.resume(GeckoSettled.Failed(e))
            }
        }
    } ?: GeckoSettled.Timeout
