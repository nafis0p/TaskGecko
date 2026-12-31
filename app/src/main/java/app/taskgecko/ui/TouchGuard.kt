package app.taskgecko.ui

import androidx.compose.ui.Modifier
import androidx.compose.ui.input.pointer.PointerEventPass
import androidx.compose.ui.input.pointer.pointerInput

/**
 * Keeps touches on an overlay from leaking through to the GeckoView page underneath.
 *
 * A live pointer-input handler is kept on the overlay so hit testing never falls through to the
 * AndroidView below, but events are not consumed: consuming here broke scrolling inside settings
 * and other overlay pages. Children still receive all taps, drags and text selection normally.
 */
internal fun Modifier.blockPointerLeaks(): Modifier = pointerInput(Unit) {
    awaitPointerEventScope {
        while (true) {
            awaitPointerEvent(PointerEventPass.Final)
        }
    }
}
