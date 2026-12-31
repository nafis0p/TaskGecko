package app.taskgecko.ui

import androidx.compose.foundation.gestures.awaitEachGesture
import androidx.compose.foundation.gestures.awaitFirstDown
import androidx.compose.ui.Modifier
import androidx.compose.ui.input.pointer.pointerInput

/**
 * Keeps touches on an overlay from leaking through to the GeckoView page underneath. Children
 * still receive their normal clicks, scrolling and text selection; this only consumes pointers
 * that no child handled.
 */
internal fun Modifier.blockPointerLeaks(): Modifier = pointerInput(Unit) {
    awaitEachGesture {
        val down = awaitFirstDown(requireUnconsumed = false)
        if (!down.isConsumed) down.consume()
        while (true) {
            val event = awaitPointerEvent()
            var anyPressed = false
            for (change in event.changes) {
                if (change.pressed) anyPressed = true
                if (!change.isConsumed) change.consume()
            }
            if (!anyPressed) break
        }
    }
}
