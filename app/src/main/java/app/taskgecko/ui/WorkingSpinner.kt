package app.taskgecko.ui

import androidx.compose.foundation.Canvas
import androidx.compose.foundation.layout.size
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.runtime.withFrameNanos
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import kotlinx.coroutines.isActive

/**
 * A compact spinner used while the AI is working. Material's indeterminate indicator changes the
 * length of its arc as it turns, which looks jerky at the small sizes used in the chat and toolbar.
 * This rotates a fixed arc at a constant speed instead, so it stays smooth and round at any size.
 *
 * The rotation is driven from the frame clock directly instead of an animation spec: Compose's
 * infinite transitions follow the system animator duration scale and stop turning when animations
 * are turned off (for example with "Remove animations"), while frame callbacks keep running.
 */
@Composable
internal fun WorkingSpinner(
    color: Color,
    modifier: Modifier = Modifier,
    size: Dp = 14.dp,
    strokeWidth: Dp = 2.dp,
    sweepAngle: Float = 280f,
    durationMillis: Int = 900,
) {
    var angle by remember { mutableFloatStateOf(0f) }
    LaunchedEffect(durationMillis) {
        val periodNs = durationMillis.coerceAtLeast(1) * 1_000_000L
        var last = withFrameNanos { it }
        while (isActive) {
            val now = withFrameNanos { it }
            // Cap a long gap (for example after the app was in the background) so the arc does
            // not jump around the circle when it resumes.
            val delta = (now - last).coerceIn(0L, 100_000_000L)
            last = now
            angle = (angle + delta * 360f / periodNs) % 360f
        }
    }
    Canvas(
        modifier
            .size(size)
            .graphicsLayer { rotationZ = angle },
    ) {
        val stroke = strokeWidth.toPx()
        val inset = stroke / 2f
        drawArc(
            color = color,
            startAngle = 0f,
            sweepAngle = sweepAngle,
            useCenter = false,
            topLeft = Offset(inset, inset),
            size = Size(this.size.width - stroke, this.size.height - stroke),
            style = Stroke(width = stroke, cap = StrokeCap.Round),
        )
    }
}
