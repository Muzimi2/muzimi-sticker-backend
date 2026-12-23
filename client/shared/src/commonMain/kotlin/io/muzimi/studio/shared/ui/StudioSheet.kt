package io.muzimi.studio.shared.ui

import androidx.compose.animation.core.Spring
import androidx.compose.animation.core.animate
import androidx.compose.animation.core.spring
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.gestures.awaitEachGesture
import androidx.compose.foundation.gestures.awaitFirstDown
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.safeDrawing
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.windowInsetsPadding
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Surface
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.input.pointer.positionChange
import androidx.compose.ui.unit.dp
import io.muzimi.studio.shared.gesture.DrawerDetent
import io.muzimi.studio.shared.gesture.ReviewDrawerController
import kotlin.time.TimeSource
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch

/**
 * Full-screen scrim with a three-detent bottom sheet panel used by import and workflow editors.
 * The sheet follows the drag handle directly, hands release velocity into a spring, and falls
 * back to solid surfaces when glass is disabled or reduced motion is active.
 */
@Composable
fun StudioSheet(
    onDismiss: () -> Unit,
    content: @Composable () -> Unit,
) {
    val palette = studioPalette()
    val reduceMotion = LocalStudioReduceMotion.current
    val glass = LocalStudioGlassEnabled.current && !reduceMotion
    val drawer = remember { ReviewDrawerController() }
    val scope = rememberCoroutineScope()
    var fraction by remember { mutableStateOf(DrawerDetent.FULL.fraction) }
    var settleJob by remember { mutableStateOf<Job?>(null) }
    PlatformBackHandler(enabled = true, onBack = onDismiss)

    fun animateTo(detent: DrawerDetent, from: Float, velocity: Float) {
        settleJob?.cancel()
        if (reduceMotion) {
            drawer.settle(detent)
            fraction = detent.fraction
            return
        }
        val target = detent.fraction
        settleJob = scope.launch {
            val mark = TimeSource.Monotonic.markNow()
            animate(
                initialValue = from,
                targetValue = target,
                initialVelocity = velocity,
                animationSpec = spring(
                    dampingRatio = 0.78f,
                    stiffness = Spring.StiffnessMediumLow,
                ),
            ) { value, _ ->
                drawer.animateFraction(value, mark.elapsedNow().inWholeMilliseconds)
                fraction = value
            }
            drawer.settle(detent)
            fraction = detent.fraction
        }
    }

    BoxWithConstraints(
        modifier = Modifier
            .fillMaxSize()
            .background(Color(0x99000000)),
    ) {
        val sheetHeightPx = constraints.maxHeight.toFloat().coerceAtLeast(1f)
        Box(
            modifier = Modifier
                .fillMaxSize()
                .clickable(
                    interactionSource = remember { MutableInteractionSource() },
                    indication = null,
                    onClick = onDismiss,
                ),
        )
        Surface(
            modifier = Modifier
                .align(Alignment.BottomCenter)
                .fillMaxWidth()
                .fillMaxHeight(fraction.coerceIn(0.3f, 1f))
                .windowInsetsPadding(WindowInsets.safeDrawing),
            shape = RoundedCornerShape(topStart = 28.dp, topEnd = 28.dp),
            color = if (glass) palette.surface.copy(alpha = 0.88f) else palette.surface,
            border = if (glass) BorderStroke(1.dp, palette.outline.copy(alpha = 0.7f)) else null,
            shadowElevation = 18.dp,
        ) {
            Column(modifier = Modifier.fillMaxSize()) {
                Box(
                    modifier = Modifier
                        .fillMaxWidth()
                        .height(26.dp)
                        .pointerInput(sheetHeightPx, reduceMotion) {
                            awaitEachGesture {
                                val down = awaitFirstDown(requireUnconsumed = false)
                                settleJob?.cancel()
                                drawer.beginTouch(
                                    heightPx = sheetHeightPx,
                                    startFractionOverride = fraction,
                                    timestampMillis = down.uptimeMillis,
                                    startVelocityFractionPerSecond = drawer.state.velocity,
                                )
                                var completed = false
                                while (!completed) {
                                    val event = awaitPointerEvent()
                                    val change = event.changes.firstOrNull { it.id == down.id }
                                    if (change == null) {
                                        animateTo(
                                            drawer.detentForRelease(drawer.state.fraction, 0f),
                                            drawer.state.fraction,
                                            0f,
                                        )
                                        completed = true
                                    } else if (!change.pressed) {
                                        val release = drawer.release(change.uptimeMillis)
                                        animateTo(release.detent, release.fromFraction, release.velocity)
                                        completed = true
                                    } else {
                                        val state = drawer.dragBy(change.positionChange().y, change.uptimeMillis)
                                        fraction = state.fraction
                                        change.consume()
                                    }
                                }
                            }
                        },
                    contentAlignment = Alignment.Center,
                ) {
                    Box(
                        modifier = Modifier
                            .width(42.dp)
                            .height(4.dp)
                            .clip(RoundedCornerShape(999.dp))
                            .background(palette.textMuted.copy(alpha = 0.5f)),
                    )
                }
                Box(
                    modifier = Modifier
                        .fillMaxWidth()
                        .weight(1f)
                        .navigationBarsPadding(),
                ) {
                    content()
                }
            }
        }
    }
}

@Composable
fun SheetHeader(
    title: String,
    subtitle: String? = null,
    onClose: () -> Unit,
    trailing: (@Composable () -> Unit)? = null,
) {
    val palette = studioPalette()
    androidx.compose.foundation.layout.Row(
        modifier = Modifier.fillMaxWidth().padding(horizontal = 18.dp, vertical = 12.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Column(modifier = Modifier.weight(1f)) {
            androidx.compose.material3.Text(
                text = title,
                style = androidx.compose.material3.MaterialTheme.typography.headlineSmall,
                color = palette.textPrimary,
            )
            if (!subtitle.isNullOrBlank()) {
                androidx.compose.material3.Text(
                    text = subtitle,
                    style = androidx.compose.material3.MaterialTheme.typography.labelMedium,
                    color = palette.textSecondary,
                )
            }
        }
        trailing?.invoke()
        androidx.compose.material3.TextButton(onClick = onClose) {
            androidx.compose.material3.Text("关闭", color = palette.textSecondary)
        }
    }
}
