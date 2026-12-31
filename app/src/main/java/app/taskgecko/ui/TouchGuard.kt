package app.taskgecko.ui

import androidx.compose.ui.Modifier
import androidx.compose.ui.input.pointer.PointerEventPass
import androidx.compose.ui.input.pointer.pointerInput

/**
 * Keeps touches on an overlay from leaking through to the GeckoView page underneath.
 *
 * Events are consumed only in the Final pass, after every child has already handled them in the
 * Main pass. That keeps a live pointer-input handler on the overlay (so Android never forwards the
 * touch to the hidden browser view) without interfering with scrolling, clicking or text selection
 * inside the overlay's own scrollable settings and panels.
 */
internal fun Modifier.blockPointerLeaks(): Modifier = pointerInput(Unit) {
    awaitPointerEventScope {
        while (true) {
            val event = awaitPointerEvent(PointerEventPass.Final)
            for (change in event.changes) {
                if (!change.isConsumed) change.consume()
            }
        }
    }
}
